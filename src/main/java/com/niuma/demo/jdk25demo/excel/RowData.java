package com.niuma.demo.jdk25demo.excel;

/**
 * 管道中传递的行数据
 * 原始字段 + 解密后的手机号
 */
public class RowData {
    private final int rowIndex;
    private final String memberId;
    private final String encryptedPhone;
    private String decryptedPhone;
    private final String points;

    public RowData(int rowIndex, String memberId, String encryptedPhone, String points) {
        this.rowIndex = rowIndex;
        this.memberId = memberId;
        this.encryptedPhone = encryptedPhone;
        this.points = points;
    }

    public int getRowIndex() { return rowIndex; }
    public String getMemberId() { return memberId; }
    public String getEncryptedPhone() { return encryptedPhone; }
    public String getDecryptedPhone() { return decryptedPhone; }
    public void setDecryptedPhone(String decryptedPhone) { this.decryptedPhone = decryptedPhone; }
    public String getPoints() { return points; }
}