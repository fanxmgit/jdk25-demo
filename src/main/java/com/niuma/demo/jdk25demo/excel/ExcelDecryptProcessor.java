package com.niuma.demo.jdk25demo.excel;

import cn.hutool.crypto.symmetric.AES;
import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.context.AnalysisContext;
import com.alibaba.excel.read.listener.ReadListener;
import com.alibaba.excel.metadata.data.ReadCellData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Excel 解密处理器
 * 使用虚拟线程实现生产者-消费者管道
 * 生产者：EasyExcel SAX 读取
 * 消费者：虚拟线程池执行 AES 解密
 * 写入器：单虚拟线程写 CSV
 */
public class ExcelDecryptProcessor {

    private static final Logger log = LoggerFactory.getLogger(ExcelDecryptProcessor.class);

    /** 毒丸信号：通知消费者和写入器结束 */
    private static final RowData POISON_PILL = new RowData(-1, null, null, null);

    /** 表头行 */
    private static final String[] HEADERS = {"会员ID", "电话", "口味王过期积分", "手机号"};

    private final KmsAesDecryptor decryptor;

    public ExcelDecryptProcessor(KmsAesDecryptor decryptor) {
        this.decryptor = decryptor;
    }

    /**
     * 执行解密流程
     * @param config 配置参数
     */
    public void process(DecryptConfig config) {
        File inputFile = new File(config.getInputFilePath());
        if (!inputFile.exists()) {
            throw new IllegalArgumentException("输入文件不存在: " + config.getInputFilePath());
        }

        // 1. 初始化 KMS 获取 AES 密钥
        log.info("正在通过 KMS 获取 AES 密钥...");
        AES aes = decryptor.initAes(config.getKmsSecretStr());
        log.info("AES 密钥获取成功");

        // 2. 创建有界队列
        BlockingQueue<RowData> decryptQueue = new ArrayBlockingQueue<>(config.getQueueCapacity());
        BlockingQueue<RowData> writeQueue = new ArrayBlockingQueue<>(config.getQueueCapacity());

        // 3. 统计计数器
        AtomicLong readCounter = new AtomicLong(0);
        AtomicLong totalRows = new AtomicLong(0);
        AtomicLong decryptSuccess = new AtomicLong(0);
        AtomicLong decryptFail = new AtomicLong(0);

        // 写入器错误状态（所有线程共享，用于在写入器崩溃时中止管道）
        AtomicReference<Throwable> writerError = new AtomicReference<>();

        // 4. 启动 CSV 写入器虚拟线程
        Thread writerThread = Thread.startVirtualThread(() -> {
            try {
                writeCsv(config.getOutputFilePath(), writeQueue, totalRows);
            } catch (Throwable t) {
                writerError.set(t);
                log.error("CSV 写入线程异常终止", t);
                // 写入器死亡后，向写队列放入毒丸，唤醒阻塞在 writeQueue.put() 上的消费者
                try {
                    writeQueue.offer(POISON_PILL, 1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        // 5. 启动 N 个解密消费者虚拟线程
        Thread[] consumers = new Thread[config.getConsumerCount()];
        for (int i = 0; i < consumers.length; i++) {
            consumers[i] = Thread.startVirtualThread(() ->
                    consumeDecrypt(decryptQueue, writeQueue, aes, decryptSuccess, decryptFail, writerError));
        }

        // 6. 加载已存在的输出 CSV 中的会员ID（用于可重复读写时跳过已处理的行）
        Set<String> existingIds = new HashSet<>();
        if (config.isSkipExisting()) {
            File outputFile = new File(config.getOutputFilePath());
            if (outputFile.exists()) {
                log.info("检测到已有输出文件，加载已解密的会员ID...");
                existingIds = loadExistingIds(config.getOutputFilePath());
                log.info("已加载 {} 个已解密的会员ID，将跳过这些行", existingIds.size());
            }
        }

        // 7. 主线程：EasyExcel 流式读取（SAX 模式，不加载全部数据到内存）
        log.info("开始读取 Excel 文件: {}", config.getInputFilePath());
        long startTime = System.currentTimeMillis();
        Set<String> skipSet = existingIds; // 可在 lambda 中引用的 final 变量

        EasyExcel.read(inputFile, new ReadListener<Map<Integer, String>>() {
            private boolean headerProcessed = false;

            @Override
            public void invokeHead(Map<Integer, ReadCellData<?>> headMap, AnalysisContext context) {
                headerProcessed = true;
            }

            @Override
            public void invoke(Map<Integer, String> rowData, AnalysisContext context) {
                if (!headerProcessed) {
                    headerProcessed = true;
                    String firstCol = rowData.get(0);
                    if (firstCol != null && (firstCol.contains("会员") || firstCol.contains("ID"))) {
                        return;
                    }
                }
                String memberId = rowData.get(0);
                String encryptedPhone = rowData.get(1);
                String points = rowData.get(2);

                // 如果该会员ID已存在输出文件中，跳过（可重复读写）
                if (skipSet.contains(memberId)) {
                    log.debug("跳过已处理的行: {}", memberId);
                    return;
                }

                RowData row = new RowData(
                        (int) readCounter.incrementAndGet(),
                        memberId,
                        encryptedPhone,
                        points
                );
                // 使用 offer 而非 put，定期检查写入器是否已崩溃
                while (true) {
                    try {
                        if (decryptQueue.offer(row, 1, TimeUnit.SECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // 写入器已崩溃，停止读取
                    if (writerError.get() != null) {
                        return;
                    }
                }
            }

            @Override
            public void doAfterAllAnalysed(AnalysisContext context) {
                log.info("Excel 读取完成，共 {} 行", readCounter.get());
            }
        }).sheet(0).doRead();

        // 如果写入器已崩溃，跳过正常关闭流程直接返回
        if (writerError.get() != null) {
            log.error("写入器已崩溃，跳过正常关闭流程");
            throw new RuntimeException("CSV 写入失败，任务终止: " + writerError.get().getMessage(), writerError.get());
        }

        // 7. 发送毒丸信号，通知消费者结束
        for (int i = 0; i < consumers.length; i++) {
            try {
                decryptQueue.put(POISON_PILL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // 8. 等待消费者线程结束
        for (Thread consumer : consumers) {
            try {
                consumer.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // 9. 发送毒丸信号给写入器
        try {
            writeQueue.put(POISON_PILL);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 10. 等待写入器结束
        try {
            writerThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // 检查写入器是否发生异常
        Throwable writeError = writerError.get();
        if (writeError != null) {
            throw new RuntimeException("CSV 写入失败，任务终止: " + writeError.getMessage(), writeError);
        }

        // 11. 统计信息
        long elapsed = System.currentTimeMillis() - startTime;
        log.info("=== 解密完成 ===");
        log.info("总行数: {}", totalRows.get());
        log.info("解密成功: {}", decryptSuccess.get());
        log.info("解密失败: {}", decryptFail.get());
        log.info("耗时: {} 秒", elapsed / 1000.0);
        log.info("输出文件: {}", config.getOutputFilePath());
    }

    /**
     * 解密消费者：从队列取数据，解密后放入写入队列
     * 写入器崩溃时通过 writerError 检测并退出，避免管道死锁
     */
    private void consumeDecrypt(BlockingQueue<RowData> decryptQueue,
                                BlockingQueue<RowData> writeQueue,
                                AES aes,
                                AtomicLong decryptSuccess,
                                AtomicLong decryptFail,
                                AtomicReference<Throwable> writerError) {
        try {
            while (true) {
                RowData row = decryptQueue.take();
                if (row == POISON_PILL) {
                    return;
                }

                // 执行解密
                String decrypted = decryptor.decryptField(row.getEncryptedPhone(), aes);
                if (decrypted != null) {
                    row.setDecryptedPhone(decrypted);
                    decryptSuccess.incrementAndGet();
                } else {
                    row.setDecryptedPhone("【解密失败】");
                    decryptFail.incrementAndGet();
                }

                // 使用 offer 而非 put，定期检查写入器是否已崩溃
                while (true) {
                    try {
                        if (writeQueue.offer(row, 1, TimeUnit.SECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (writerError.get() != null) {
                        log.warn("检测到写入器崩溃，消费者退出");
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * CSV 写入器：从队列取数据，写入 CSV 文件
     */
    private void writeCsv(String outputPath, BlockingQueue<RowData> writeQueue, AtomicLong totalRows) {
        // 使用 UTF-8 with BOM 编码，确保 Excel 直接打开时中文正常显示
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(outputPath), StandardCharsets.UTF_8))) {

            // 写入 BOM
            writer.write('﻿');

            // 写入表头
            writer.write(String.join(",", HEADERS));
            writer.newLine();

            // 逐行写入数据
            while (true) {
                RowData row = writeQueue.take();
                if (row == POISON_PILL) {
                    writer.flush();
                    return;
                }

                // CSV 转义：如果字段包含逗号或引号，需要包裹
                String line = String.format("%s,%s,%s,%s",
                        escapeCsv(row.getMemberId()),
                        escapeCsv(row.getEncryptedPhone()),
                        escapeCsv(row.getPoints()),
                        escapeCsv(row.getDecryptedPhone())
                );
                writer.write(line);
                writer.newLine();

                long count = totalRows.incrementAndGet();
                if (count % 100000 == 0) {
                    writer.flush();
                    log.info("已写入 {} 行...", count);
                }
            }
        } catch (IOException e) {
            // 异常由外层虚拟线程的 catch 捕获并记录到 writerError，不会导致管道死锁
            throw new RuntimeException("CSV 写入失败", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * CSV 字段转义：如果包含逗号、引号或换行，用双引号包裹
     */
    private static String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    /**
     * 从已有输出 CSV 中加载已解密的会员ID
     * 用于可重复读写时跳过已处理的行
     */
    private Set<String> loadExistingIds(String outputPath) {
        try (BufferedReader reader = Files.newBufferedReader(Paths.get(outputPath), StandardCharsets.UTF_8)) {
            // 跳过第一行表头
            String header = reader.readLine();
            if (header == null) {
                return new HashSet<>();
            }
            return reader.lines()
                    .map(line -> {
                        // CSV 解析：取第一列（会员ID），处理引号包裹的情况
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) return "";
                        if (trimmed.startsWith("\"")) {
                            int end = trimmed.indexOf('"', 1);
                            if (end > 0) {
                                return trimmed.substring(1, end).replace("\"\"", "\"");
                            }
                        }
                        int comma = trimmed.indexOf(',');
                        return comma > 0 ? trimmed.substring(0, comma) : trimmed;
                    })
                    .filter(id -> !id.isEmpty())
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            log.warn("读取已有输出文件失败，将从头开始处理: {}", e.getMessage());
            return new HashSet<>();
        }
    }
}