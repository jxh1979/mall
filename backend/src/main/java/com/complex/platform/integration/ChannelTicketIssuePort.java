package com.complex.platform.integration;

// 文件版本：V0.02

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 批6 第三方通票回流 → 本地出票端口（integration → ticketing 单向依赖的窄接口）。
 *
 * <p>实现方（{@link TicketingChannelTicketIssueAdapter}）走既有出票主链：
 * 下单（sales_channel=具体渠道，结算 S11 渠道费据此按渠道解析）→ 支付意图 → 支付确认 → 出票
 * （权益拆分/票码防伪/分摊快照/S3 父票/S11 分项价全部复用，不另造出票路径）。
 * 全链幂等键由 idempotencyBase 派生（同一渠道订单号重复回流只出一次票）。
 */
public interface ChannelTicketIssuePort {

    IssueResult issue(IssueCommand command);

    /** 第 1196 条（BSM:859「系统须从设计上避免」付款成功而出票失败）：登记映射时当场核对票种在、价格规则能卖；规则为空＝按门市价。 */
    void requireMappable(String ticketTypeId, String priceRuleId);

    /** 停售时不承接外部新订单；有实收款才附原路待退款编号，零金额只拒单。 */
    Optional<RejectionResult> rejectSuspendedPayment(IssueCommand command, String sourceId,
            long amountCent, String originalPaymentRef, String merchantId);

    /** 自动对账系统取数：按本地票订单 id 取实收金额（平台侧期望值，直读 ticket_orders 真源）。 */
    Optional<Long> findOrderAmountCent(String ticketOrderId);

    record IssueCommand(
            String idempotencyBase,
            String ticketTypeId,
            String priceRuleId,
            int quantity,
            LocalDate visitDate,
            String salesChannel,
            String buyerPhone,
            String reason,
            // 第十八批 DH 段第 395 条 E1C-R1（追-71）：客人在第三方平台付款成功的时刻，回流报文 paid_at；空＝没给或格式不对。
            Instant customerPaidAt
    ) {
        public IssueCommand(String idempotencyBase, String ticketTypeId, String priceRuleId, int quantity,
                LocalDate visitDate, String salesChannel, String buyerPhone, String reason) {
            this(idempotencyBase, ticketTypeId, priceRuleId, quantity, visitDate, salesChannel, buyerPhone, reason, null);
        }
    }

    record RejectionResult(String refundId) {
    }

    record IssueResult(
            String ticketOrderId,
            String orderNo,
            long amountCent,
            int issuedTicketCount,
            int issuedEntitlementCount
    ) {
    }
}
