package com.niuma.demo.jdk25demo.excel;

/**
 * Excel 解密任务配置
 * 所有参数可在此集中修改，便于后续迁移到配置文件
 */
public class DecryptConfig {

    /** KMS 加密的密钥密文（从腾讯云 KMS 控制台获取） */
    private String kmsSecretStr = "w7W64j2JPrHUySl8la1x6MKE5Orq6qAm/Mdw1nn6EU9219ZOTMqX5w5DXy8wdLtcLjYQ4OweN/jWMXmjwkA/pQ==-k-fKVP3WIlGpg8m9LMW4jEkQ==-k-yLnjqtz2eR4dmwWNj00Dl8xYGJOKOlIzbLwhBADdojLtma747iCqe21h12CHGEwohSRboypaccYYA3T09Uub2V4o6eA=";

    /** 输入 xlsx 文件路径 */
    private String inputFilePath = "D:\\WXWork\\1688855864462709\\Cache\\File\\2026-08\\口味王过期积分.xlsx";

    /** 输出 CSV 文件路径（自动生成，可覆盖） */
    private String outputFilePath;

    /** 电话列索引（0-based） */
    private int phoneColumnIndex = 1;

    /** 虚拟线程消费者数量 */
    private int consumerCount = 64;

    /** 有界队列容量 */
    private int queueCapacity = 10000;

    /** 输入文件扩展名（用于自动生成输出路径） */
    private static final String INPUT_EXTENSION = ".xlsx";
    private static final String OUTPUT_EXTENSION = "_解密.csv";

    public DecryptConfig() {
        // 自动生成输出路径：将输入文件扩展名替换为 _解密.csv
        this.outputFilePath = generateOutputPath(inputFilePath);
    }

    private static String generateOutputPath(String inputPath) {
        if (inputPath == null || inputPath.isEmpty()) {
            return "output.csv";
        }
        int extIndex = inputPath.lastIndexOf(INPUT_EXTENSION);
        if (extIndex != -1) {
            return inputPath.substring(0, extIndex) + OUTPUT_EXTENSION;
        }
        return inputPath + OUTPUT_EXTENSION;
    }

    // Getters
    public String getKmsSecretStr() { return kmsSecretStr; }
    public String getInputFilePath() { return inputFilePath; }
    public String getOutputFilePath() { return outputFilePath; }
    public int getPhoneColumnIndex() { return phoneColumnIndex; }
    public int getConsumerCount() { return consumerCount; }
    public int getQueueCapacity() { return queueCapacity; }

    // Builder-style setters
    public DecryptConfig setInputFilePath(String inputFilePath) {
        this.inputFilePath = inputFilePath;
        this.outputFilePath = generateOutputPath(inputFilePath);
        return this;
    }
    public DecryptConfig setOutputFilePath(String outputFilePath) {
        this.outputFilePath = outputFilePath;
        return this;
    }
    public DecryptConfig setConsumerCount(int consumerCount) {
        this.consumerCount = consumerCount;
        return this;
    }
}