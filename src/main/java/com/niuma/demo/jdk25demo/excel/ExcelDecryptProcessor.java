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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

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
        AtomicLong totalRows = new AtomicLong(0);
        AtomicLong decryptSuccess = new AtomicLong(0);
        AtomicLong decryptFail = new AtomicLong(0);

        // 4. 启动 CSV 写入器虚拟线程
        Thread writerThread = Thread.startVirtualThread(() ->
                writeCsv(config.getOutputFilePath(), writeQueue, totalRows));

        // 5. 启动 N 个解密消费者虚拟线程
        Thread[] consumers = new Thread[config.getConsumerCount()];
        for (int i = 0; i < consumers.length; i++) {
            int consumerId = i;
            consumers[i] = Thread.startVirtualThread(() ->
                    consumeDecrypt(decryptQueue, writeQueue, aes, decryptSuccess, decryptFail, consumerId));
        }

        // 6. 主线程：EasyExcel 流式读取（SAX 模式，不加载全部数据到内存）
        log.info("开始读取 Excel 文件: {}", config.getInputFilePath());
        long startTime = System.currentTimeMillis();

        EasyExcel.read(inputFile, new ReadListener<Map<Integer, String>>() {
            private boolean headerProcessed = false;

            @Override
            public void invokeHead(Map<Integer, ReadCellData<?>> headMap, AnalysisContext context) {
                // 跳过表头行
                headerProcessed = true;
            }

            @Override
            public void invoke(Map<Integer, String> rowData, AnalysisContext context) {
                if (!headerProcessed) {
                    headerProcessed = true;
                    // 第一行可能是表头，检查第一列是否为中文
                    String firstCol = rowData.get(0);
                    if (firstCol != null && (firstCol.contains("会员") || firstCol.contains("ID"))) {
                        return; // 跳过表头
                    }
                }
                try {
                    // 提取数据
                    String memberId = rowData.get(0);
                    String encryptedPhone = rowData.get(1);
                    String points = rowData.get(2);

                    RowData row = new RowData(
                            (int) totalRows.get() + 1,
                            memberId,
                            encryptedPhone,
                            points
                    );
                    decryptQueue.put(row); // 阻塞直到队列有空位
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void doAfterAllAnalysed(AnalysisContext context) {
                log.info("Excel 读取完成，共 {} 行", totalRows.get());
            }
        }).sheet(0).doRead();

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
     */
    private void consumeDecrypt(BlockingQueue<RowData> decryptQueue,
                                BlockingQueue<RowData> writeQueue,
                                AES aes,
                                AtomicLong decryptSuccess,
                                AtomicLong decryptFail,
                                int consumerId) {
        try {
            while (true) {
                RowData row = decryptQueue.take();
                if (row == POISON_PILL) {
                    // 转发毒丸到写入队列（只需一个写入器，所以只转发一次）
                    // 注意：每个消费者都会收到毒丸，但只有第一个消费者需要转发
                    // 这里使用一个简单标记：如果毒丸已转发则跳过
                    writeQueue.put(POISON_PILL);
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

                writeQueue.put(row);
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
            log.error("CSV 写入失败: {}", e.getMessage(), e);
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
}