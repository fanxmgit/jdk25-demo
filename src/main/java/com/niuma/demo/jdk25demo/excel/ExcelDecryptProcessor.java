package com.niuma.demo.jdk25demo.excel;

import cn.hutool.crypto.symmetric.AES;
import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.context.AnalysisContext;
import com.alibaba.excel.read.listener.ReadListener;
import com.alibaba.excel.metadata.data.ReadCellData;
import com.alibaba.excel.write.metadata.WriteSheet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
 * 写入器：单虚拟线程写 XLSX（字符串单元格，避免 Excel 打开时长数字变科学计数法）
 */
public class ExcelDecryptProcessor {

    private static final Logger log = LoggerFactory.getLogger(ExcelDecryptProcessor.class);

    /** 毒丸信号：通知消费者和写入器结束 */
    private static final RowData POISON_PILL = new RowData(-1, null, null, null);

    /** 表头行（不含加密手机号，输出仅保留：会员ID、积分、解密后的手机号） */
    private static final String[] HEADERS = {"会员ID", "和成过期积分", "手机号"};

    /** EasyExcel 表头定义（外层为列，内层为该列的表头行，这里 4 列各 1 行） */
    private static final List<List<String>> HEAD = Arrays.stream(HEADERS)
            .map(Collections::singletonList)
            .collect(Collectors.toList());

    /** 写入目标 sheet（WriteSheet 只是参数持有者，可安全复用） */
    private static final WriteSheet SHEET = EasyExcel.writerSheet(0, "Sheet1").build();

    /** 每个输出 xlsx 分片文件的最大数据行数（不含表头），需小于 xlsx 单 sheet 上限 1,048,576 行 */
    private static final long ROWS_PER_FILE = 1_000_000L;

    /** 写入缓冲批次大小：攒一批再调用 EasyExcel 写入，减少调用开销 */
    private static final int WRITE_BATCH_SIZE = 1000;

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

        // 4. 启动 XLSX 写入器虚拟线程
        Thread writerThread = Thread.startVirtualThread(() -> {
            try {
                writeXlsx(config.getOutputFilePath(), writeQueue, totalRows);
            } catch (Throwable t) {
                writerError.set(t);
                log.error("XLSX 写入线程异常终止", t);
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

        // 6. 加载已存在的输出 xlsx 中的会员ID（用于可重复读写时跳过已处理的行）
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
            throw new RuntimeException("XLSX 写入失败，任务终止: " + writerError.get().getMessage(), writerError.get());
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
            throw new RuntimeException("XLSX 写入失败，任务终止: " + writeError.getMessage(), writeError);
        }

        // 11. 统计信息
        long elapsed = System.currentTimeMillis() - startTime;
        log.info("=== 解密完成 ===");
        log.info("总行数: {}", totalRows.get());
        log.info("解密成功: {}", decryptSuccess.get());
        log.info("解密失败: {}", decryptFail.get());
        log.info("耗时: {} 秒", elapsed / 1000.0);
        log.info("输出文件: {} (每 {} 行一个分片文件, 如 xxx_解密_1.xlsx)", config.getOutputFilePath(), ROWS_PER_FILE);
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
     * XLSX 写入器：从队列取数据，通过 EasyExcel 写入 xlsx 文件
     * 所有列均以字符串写入（文本单元格），避免 Excel 打开时长数字显示为科学计数法
     * 每写满 ROWS_PER_FILE 行自动切换下一个分片文件（xlsx 单 sheet 上限 1,048,576 行）
     */
    private void writeXlsx(String outputPath, BlockingQueue<RowData> writeQueue, AtomicLong totalRows) {
        int partNumber = 1;
        long rowsInCurrentFile = 0;
        ExcelWriter excelWriter = null;
        List<List<String>> buffer = new ArrayList<>(WRITE_BATCH_SIZE);
        try {
            while (true) {
                RowData row = writeQueue.take();
                if (row == POISON_PILL) {
                    break;
                }

                // 懒创建分片文件：首个数据行到达时才创建，避免生成仅有表头的空文件
                if (excelWriter == null) {
                    excelWriter = openXlsxWriter(partOutputPath(outputPath, partNumber));
                    log.info("开始写入分片文件: {}", partOutputPath(outputPath, partNumber));
                }

                buffer.add(Arrays.asList(
                        nvl(row.getMemberId()),
                        nvl(row.getPoints()),
                        nvl(row.getDecryptedPhone())
                ));
                rowsInCurrentFile++;

                if (buffer.size() >= WRITE_BATCH_SIZE) {
                    excelWriter.write(buffer, SHEET);
                    buffer.clear();
                }

                long count = totalRows.incrementAndGet();
                // 写满一个分片，关闭并切换下一个文件
                if (rowsInCurrentFile >= ROWS_PER_FILE) {
                    if (!buffer.isEmpty()) {
                        excelWriter.write(buffer, SHEET);
                        buffer.clear();
                    }
                    excelWriter.finish();
                    excelWriter = null;
                    log.info("分片文件 {} 已写满 {} 行，切换到下一个分片",
                            partOutputPath(outputPath, partNumber), rowsInCurrentFile);
                    partNumber++;
                    rowsInCurrentFile = 0;
                } else if (count % 10000 == 0) {
                    log.info("已写入 {} 行...", count);
                }
            }

            // 收到毒丸，正常收尾
            if (excelWriter != null) {
                if (!buffer.isEmpty()) {
                    excelWriter.write(buffer, SHEET);
                    buffer.clear();
                }
                excelWriter.finish();
                excelWriter = null;
                log.info("写入完成，最后一个分片文件: {}", partOutputPath(outputPath, partNumber));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (excelWriter != null) {
                try {
                    excelWriter.finish();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 生成第 N 个分片文件的路径
     * 例：xxx_解密.xlsx → xxx_解密_1.xlsx, xxx_解密_2.xlsx ...
     */
    private static String partOutputPath(String baseOutputPath, int partNumber) {
        int extIndex = baseOutputPath.lastIndexOf('.');
        if (extIndex != -1) {
            return baseOutputPath.substring(0, extIndex) + "_" + partNumber + baseOutputPath.substring(extIndex);
        }
        return baseOutputPath + "_" + partNumber;
    }

    /**
     * 打开一个新的分片文件写入器并写入表头
     */
    private static ExcelWriter openXlsxWriter(String partPath) {
        return EasyExcel.write(partPath).head(HEAD).build();
    }

    /** null 转空字符串 */
    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /**
     * 从已有输出文件中加载已解密的会员ID（扫描所有 xlsx 分片文件）
     * 用于可重复读写时跳过已处理的行
     */
    private Set<String> loadExistingIds(String outputPath) {
        Set<String> ids = new HashSet<>();
        for (Path file : collectOutputFiles(outputPath)) {
            try {
                EasyExcel.read(file.toFile(), new ReadListener<Map<Integer, String>>() {
                    @Override
                    public void invoke(Map<Integer, String> data, AnalysisContext context) {
                        String id = data.get(0);
                        if (id != null && !id.isEmpty()) {
                            ids.add(id);
                        }
                    }

                    @Override
                    public void doAfterAllAnalysed(AnalysisContext context) {
                    }
                }).headRowNumber(1).sheet(0).doRead();
            } catch (Exception e) {
                log.warn("读取已有输出文件失败，忽略该文件: {} ({})", file, e.getMessage());
            }
        }
        return ids;
    }

    /**
     * 收集已有的输出文件：旧的单文件输出（xxx_解密.xlsx）+ 全部分片文件（xxx_解密_N.xlsx）
     */
    private static List<Path> collectOutputFiles(String outputPath) {
        List<Path> files = new ArrayList<>();
        Path base = Paths.get(outputPath);
        Path dir = base.getParent() == null ? Paths.get(".") : base.getParent();
        String baseName = base.getFileName().toString();

        // 兼容旧的单文件输出
        if (Files.exists(base)) {
            files.add(base);
        }

        // 扫描分片文件
        int extIndex = baseName.lastIndexOf('.');
        String prefix = extIndex != -1 ? baseName.substring(0, extIndex) : baseName;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, prefix + "_*.xlsx")) {
            for (Path path : stream) {
                if (!path.equals(base)) {
                    files.add(path);
                }
            }
        } catch (IOException e) {
            log.warn("扫描分片文件失败: {}", e.getMessage());
        }
        return files;
    }
}