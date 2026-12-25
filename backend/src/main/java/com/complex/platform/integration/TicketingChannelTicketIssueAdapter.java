package com.complex.platform.integration;

// 文件版本：V0.04

import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketPaymentIntentRecord;
import com.complex.platform.ticketing.IssuedTicketResponse;
import com.complex.platform.ticketing.TicketingService;
import com.complex.platform.ticketing.dto.ConfirmTicketOrderPaymentRequest;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import com.complex.platform.ticketing.dto.TicketOrderRequest;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 批6 {@link ChannelTicketIssuePort} 实现：第三方渠道门票回流走既有出票主链（不另造出票路径）。
 * 172-R1：单店票按票种所属酒吧下单（BSM:749「经第三方渠道售出也不改变该归属」），通票不带酒吧。
 *
 * <p>四步全链（每步各自幂等，键由 idempotencyBase 派生，重复回流全链重放同一结果）：
 * <ol>
 *   <li>下单：sales_channel=具体渠道（meituan/douyin…）→ 结算 S11 渠道费按 ticket_orders.sales_channel
 *       解析该渠道费率（channel_fee_configs 渠道专属&gt;通用，V327/V381 比例/固定额两模式）；</li>
 *   <li>支付意图：渠道即支付通道（客人已在第三方付讫，本地登记该渠道收款）；</li>
 *   <li>支付确认：paid_at=确认时刻（强制口径:下单+支付时间都记）；</li>
 *   <li>出票：权益拆分/票码防伪（HMAC 动态码）/收入分摊快照/S3 父票实例/S11 分项价校验全部复用。</li>
 * </ol>
 * 渠道客人非本地会员（customerId=null）：积分入账事件由 customer 域按无会员单跳过，语义正确。
 */
@Component
public class TicketingChannelTicketIssueAdapter implements ChannelTicketIssuePort {

    private final TicketingService ticketingService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.ticketing.TicketOrderService orderService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.finance.FinanceService financeService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.ticketing.TicketCustomerPaidAt customerPaidAt;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.ticketing.TicketingRepository tickets;

    public TicketingChannelTicketIssueAdapter(TicketingService ticketingService) {
        this.ticketingService = ticketingService;
    }

    @Override
    public void requireMappable(String ticketTypeId, String priceRuleId) {
        tickets.findTicketTypeById(ticketTypeId)
                .orElseThrow(() -> ApiException.notFound("TICKET_TYPE_NOT_FOUND", "票种不存在或已被删除"));
        if (priceRuleId != null) {
            orderService.requireSellablePriceRule(ticketTypeId, priceRuleId);
        }
    }

    @Override
    public Optional<RejectionResult> rejectSuspendedPayment(IssueCommand command, String sourceId,
            long amountCent, String originalPaymentRef, String merchantId) {
        if (!orderService.amusementSalesSuspended(command.ticketTypeId(), merchantId)) return Optional.empty();
        if (amountCent == 0) return Optional.of(new RejectionResult(null));
        return Optional.of(new RejectionResult(financeService.recordRejectedTicketPaymentRefund(
                "channel_ticket_rejection", sourceId, amountCent, command.salesChannel(), originalPaymentRef,
                merchantId, merchantId, orderService.resolveSaleProjectId(command.ticketTypeId(), false),
                "全园故障停售期间渠道晚回流不予受理，核实原收款后按原渠道退款")));
    }

    @Override
    public IssueResult issue(IssueCommand command) {
        java.time.Instant receivedAt = java.time.Instant.now();
        TicketOrderRecord order = ticketingService.createTicketOrder(new TicketOrderRequest(
                command.idempotencyBase() + "_order",
                command.reason(),
                List.of(),
                command.ticketTypeId(),
                command.priceRuleId(),
                command.quantity(),
                command.visitDate(),
                command.salesChannel(),
                command.buyerPhone(),
                null,
                Map.of(),
                orderService.ticketTypeBarId(command.ticketTypeId())
        ));
        TicketPaymentIntentRecord intent = ticketingService.createTicketOrderPayIntent(order.id(),
                new PaymentIntentRequest(
                        command.idempotencyBase() + "_pay",
                        command.reason(),
                        List.of(),
                        "ticket_order",
                        order.id(),
                        order.amountCent(),
                        "CNY",
                        command.salesChannel()
                ));
        // 第十八批 DH 段第 395 条 E1C-R1（追-71）：存客人在第三方平台付款成功的时刻，只写一次、不改 paid_at。
        // 第十八批 DU 段第 513 条 513-R1（JDU-18）：在确认收款之前记，确认时锁通路费与佣金、出票时定计费月与通票方案都按这一刻；晚于收到的按收到封顶。
        if (command.customerPaidAt() != null) {
            customerPaidAt.record(order.id(), command.customerPaidAt(), receivedAt);
        }
        ticketingService.confirmTicketOrderPayment(order.id(),
                new ConfirmTicketOrderPaymentRequest(command.idempotencyBase() + "_confirm", intent.id(), null));
        IssuedTicketResponse issued = ticketingService.issueTicketOrder(order.id(),
                new StatusChangeRequest(command.idempotencyBase() + "_issue", null, command.reason(), List.of()));
        return new IssueResult(
                order.id(),
                order.orderNo(),
                order.amountCent(),
                // 按张出票（AUD-066）：一单 quantity 张 = quantity 个父票实例。
                order.quantity(),
                issued.issuedEntitlements().size()
        );
    }

    @Override
    public Optional<Long> findOrderAmountCent(String ticketOrderId) {
        return ticketingService.findTicketOrderById(ticketOrderId).map(TicketOrderRecord::amountCent);
    }
}
