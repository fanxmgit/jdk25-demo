package com.niuma.demo.jdk25demo.excel;

import cn.hutool.core.codec.Base64;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.crypto.symmetric.AES;
import com.tencentcloudapi.common.Credential;
import com.tencentcloudapi.common.exception.TencentCloudSDKException;
import com.tencentcloudapi.common.profile.ClientProfile;
import com.tencentcloudapi.common.profile.HttpProfile;
import com.tencentcloudapi.kms.v20190118.KmsClient;
import com.tencentcloudapi.kms.v20190118.models.DecryptRequest;
import com.tencentcloudapi.kms.v20190118.models.DecryptResponse;

import java.nio.charset.StandardCharsets;

/**
 * 腾讯 KMS + AES 解密器
 * 调用 KMS 解密密钥密文，然后用 AES 解密具体字段
 */
public class KmsAesDecryptor {

    private static final String KMS_ENDPOINT = "kms.tencentcloudapi.com";
    private static final String REGION = "ap-guangzhou";

    // 从环境变量读取腾讯云凭证
    // 运行前需设置：
    //   export TENCENT_SECRET_ID="<your-secret-id>"
    //   export TENCENT_SECRET_KEY="<your-secret-key>"
    private static final String SECRET_ID = getEnvOrThrow("TENCENT_SECRET_ID");
    private static final String SECRET_KEY = getEnvOrThrow("TENCENT_SECRET_KEY");

    private final KmsClient kmsClient;

    public KmsAesDecryptor() {
        this.kmsClient = initKmsClient();
    }

    private KmsClient initKmsClient() {
        Credential cred = new Credential(SECRET_ID, SECRET_KEY);
        HttpProfile httpProfile = new HttpProfile();
        httpProfile.setEndpoint(KMS_ENDPOINT);
        ClientProfile clientProfile = new ClientProfile();
        clientProfile.setHttpProfile(httpProfile);
        return new KmsClient(cred, REGION, clientProfile);
    }

    /**
     * 调用 KMS 解密密钥密文，构建 AES 对象
     * @param secretStr KMS 加密的密钥密文
     * @return AES 加解密对象
     */
    public AES initAes(String secretStr) {
        try {
            DecryptRequest req = new DecryptRequest();
            req.setCiphertextBlob(secretStr);
            DecryptResponse resp = kmsClient.Decrypt(req);

            String plaintext = resp.getPlaintext();
            byte[] secret = plaintext.getBytes(StandardCharsets.UTF_8);
            if (Base64.isBase64(plaintext)) {
                secret = Base64.decode(plaintext);
            }
            return SecureUtil.aes(secret);
        } catch (TencentCloudSDKException e) {
            throw new RuntimeException("KMS 解密密钥失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解密单个加密字段
     * @param ciphertext Base64 编码的 AES 密文
     * @param aes AES 对象
     * @return 解密后的明文，解密失败返回 null
     */
    public String decryptField(String ciphertext, AES aes) {
        if (ciphertext == null || ciphertext.isEmpty()) {
            return null;
        }
        try {
            return aes.decryptStr(ciphertext);
        } catch (Exception e) {
            // 解密失败返回 null，由调用方处理
            return null;
        }
    }

    /**
     * 从环境变量读取值，缺失则抛出异常
     */
    private static String getEnvOrThrow(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("环境变量未设置: " + name
                    + "。请设置此环境变量后再运行解密任务。");
        }
        return value;
    }
}