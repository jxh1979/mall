package com.complex.platform.serviceorder;

import java.time.Instant;

/** 一家酒吧的公司收款码；还没填的收款码和更新时间为空。 */
public record ServicePayConfigRecord(String barId, String barName, String qrContent, Instant updatedAt) {
}
