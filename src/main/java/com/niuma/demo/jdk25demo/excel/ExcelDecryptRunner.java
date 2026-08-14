package com.niuma.demo.jdk25demo.excel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Spring Boot 启动时执行 Excel 解密任务
 * 通过 excel-decrypt.enabled=true 开启
 */
@Component
@ConditionalOnProperty(name = "excel-decrypt.enabled", havingValue = "true")
public class ExcelDecryptRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(ExcelDecryptRunner.class);

    @Override
    public void run(String... args) {
        log.info("Excel 解密任务启动...");

        DecryptConfig config = new DecryptConfig();
        // 可通过命令行参数覆盖输入文件路径: --excel-decrypt.input="D:\path\to\file.xlsx"
        for (String arg : args) {
            if (arg.startsWith("--excel-decrypt.input=")) {
                String inputPath = arg.substring("--excel-decrypt.input=".length());
                config.setInputFilePath(inputPath);
                log.info("从命令行参数获取输入文件: {}", inputPath);
            }
        }

        KmsAesDecryptor decryptor = new KmsAesDecryptor();
        ExcelDecryptProcessor processor = new ExcelDecryptProcessor(decryptor);
        processor.process(config);

        log.info("Excel 解密任务完成");
    }
}