package com.niuma.demo.jdk25demo.excel;

/**
 * @author fanxiaoming
 * @since 2026/8/14 10:56
 */
public class PropUtils {

    /**
     * 从环境变量读取值，缺失则抛出异常
     */
    public static String getEnvOrThrow(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("环境变量未设置: " + name
                + "。请设置此环境变量后再运行解密任务。");
        }
        return value;
    }
}
