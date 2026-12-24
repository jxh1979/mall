package com.complex.platform.finance.gateway;

// 文件版本：V0.03

/**
 * 支付渠道端口（端口/适配器模式，用户口径：第三方/支付一律"预留接口 + 能力开关默认关"）。
 *
 * <p>所有真实第三方支付交互（收款下单、状态查询、退款打款）经此端口抽象，
 * 业务侧（finance 支付意图 / 退款、储值退款打款）只依赖本接口，
 * 不直接耦合任何厂商 SDK。
 *
 * <p>路由由 {@link PaymentGatewayRouter} 按能力开关 {@code payment.gateway.enabled} 决定：
 * <ul>
 *   <li>开关关（默认）→ {@link DisabledPaymentGateway}：返回 {@code RESERVED}，
 *       不调外部，业务回退现有内部/占位结算（人工/内部确认，不阻塞）。</li>
 *   <li>开关开 → {@link ReservedPaymentGateway}：当前无真实厂商=占位实现，返回 {@code NOT_CONFIGURED}
 *       （留接缝，接入真实 SDK 后替换此实现）。</li>
 * </ul>
 *
 * <p>接入真实渠道时必须一并做到（第十八批第 868 条）：
 * <ul>
 *   <li>下单、查单、退款的网络调用移到数据库事务之外，每次 3 秒内超时。现在 FinanceService 的 createIntent、gatewayReportsPaid、
 *       confirmOnlinePaymentIntent 都在事务里调用，渠道一慢就占满数据库连接，核销和收银跟着排队。</li>
 *   <li>渠道单按 {@link PaymentGatewayRequest#expiresAt()} 设失效时间：结算作业只查 24 小时内创建的付款单，失效更晚的付成了没人查。</li>
 *   <li>查单超时或网络不通必须抛异常（不用 ApiException），不得返回 PENDING 或 FAILED：关单作业把这两种结果和 ApiException 都当没付款，
 *       会把客人已付成的单关掉（第 1101 条）。</li>
 * </ul>
 */
public interface PaymentGatewayPort {

    /** 发起收款（对应支付意图）。 */
    PaymentGatewayResult initiatePayment(PaymentGatewayRequest request);

    /** 查询渠道侧支付状态。 */
    PaymentGatewayResult queryStatus(String gatewayRef);

    /** 退款查询与收款查询分离；适配器未实现时不得把原收款成功当成退款成功。 */
    default PaymentGatewayResult queryRefund(PaymentGatewayRequest refundRequest, String refundGatewayRef) {
        return PaymentGatewayResult.notConfigured("退款查询渠道未配置");
    }

    /** 退款打款（储值退款 / finance 退款）。 */
    PaymentGatewayResult refund(PaymentGatewayRequest request);
}
