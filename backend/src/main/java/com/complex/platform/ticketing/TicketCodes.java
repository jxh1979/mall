package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeFormatter;

/**
 * 第 867 条（2026-12-22 操作员定票码 64 位、带防伪验证时间戳、只用数字和字母）：动态核销码 64 位＝签发时刻 17 位（北京时间到毫秒）＋随机 47 位；
 * 固定票号 24 位＝类别 1 位＋年份 2 位＋随机 21 位，只用来查单对账，不能核销。
 */
public final class TicketCodes {

    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter ISSUED_AT = DateTimeFormatter.ofPattern("uuuuMMddHHmmssSSS").withZone(LocalZone.ID);

    private TicketCodes() {
    }

    static String dynamic(Instant issuedAt) {
        return fill(ISSUED_AT.format(issuedAt), 64);
    }

    /** 类别：P＝门票，C＝补偿。 */
    public static String entitlementCode(char kind, Instant issuedAt) {
        return fill(kind + ISSUED_AT.format(issuedAt).substring(2, 4), 24);
    }

    static boolean isDynamic(String payload) {
        return payload.matches("\\d{17}[0-9A-Z]{47}");
    }

    /** BSM:585「凡是出示出来给人验证的二维码……都不是一张固定的图」：核销口只认动态码。 */
    static String requireDynamic(String payload) {
        if (!isDynamic(payload)) {
            throw ApiException.badRequest("DYNAMIC_CODE_REQUIRED", "请客人打开票码出示动态二维码");
        }
        return payload;
    }

    private static String fill(String prefix, int length) {
        StringBuilder code = new StringBuilder(prefix);
        while (code.length() < length) {
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }
}
