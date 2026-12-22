package com.complex.platform.ticketing;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 第 476 条（ENUM:148「局部设备或单个项目故障，才允许在客人付款前明确提示后继续销售。」）：票种所含游乐项目当前的故障提示，由 amusement 域实现；
 * 只提示，不拦销售（全园故障停售见 {@link ParkWideFaultSalesGate}）。
 */
public interface TicketFaultNotices {

    /** 票种编号 → 提示句；没有故障的票种不在结果里。 */
    Map<String, List<String>> notices(Collection<String> ticketTypeIds);
}
