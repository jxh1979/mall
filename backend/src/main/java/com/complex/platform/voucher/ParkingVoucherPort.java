package com.complex.platform.voucher;

// 文件版本：V0.01

/** 第 886 条（BSM:1437「用积分兑换」）：积分兑换发出停车抵免券后，把停车一侧的登记与锁价交给停车场做。 */
public interface ParkingVoucherPort {

    /** 登记这张兑换券归哪个综合体（取兑换目录项的）、抵多少分钟，并锁内部结算额；重复登记不变，登记不了就抛错、整笔兑换不成立。 */
    void registerRedeemed(VoucherInstanceRecord voucher, String catalogItemId);
}
