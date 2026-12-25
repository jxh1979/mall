package com.complex.platform.bar;

// 文件版本：V0.07

import static com.complex.platform.bar.BarPayrollSupport.*;
import com.complex.platform.common.money.MoneyRounding;
import java.time.LocalDate;
import java.util.*;
import org.springframework.stereotype.Service;

/** 在原业务事务内记录收费来源和拆合收款去向，不重新解释当前台位人员。 */
@Service
public class BarPayrollSourceService {
    private final BarPayrollSupport p;
    private final BarPayrollRuleService rules;
    BarPayrollSourceService(BarPayrollSupport p,BarPayrollRuleService rules) {this.p=p;this.rules=rules;}
    record Origin(String session,String table,String project,String merchant,LocalDate date) {}
    private Origin origin(String order) {
        return p.jdbc.query("SELECT * FROM bar_order_service_sources WHERE order_id=?",(rs,n)->new Origin(
            rs.getString("session_id"),rs.getString("table_id"),rs.getString("project_id"),rs.getString("merchant_id"),rs.getDate("business_date").toLocalDate()),
            order).stream().findFirst().orElseThrow(()->conflict("BAR_SERVICE_SOURCE_REQUIRED","订单没有创建时锁定的服务场次，须按补录复核流程补齐，不能倒推当前负责人"));
    }
    /** 这张账单还该收多少服务费；restored 是马上要加回来的商品额（退品被驳回）。 */
    long requiredCharge(BarBillRecord bill,long restored) {
        return chargeDue(bill.orderId(),bill.tableId(),feeBase(bill.orderId())+restored);
    }
    /** 第 1108 条（BSM:1077「消费额的固定比例」；PGM:303「不会因为重试就重复扣款」）：这张订单按在收的消费该收、还没记进在收账单的服务费。 */
    long chargeDue(String order,String table,long base) {
        String type=p.jdbc.queryForObject("SELECT table_type FROM bar_tables WHERE id=?",String.class,table);
        if(!Set.of("card_seat","vip").contains(type))return 0;
        long charged=p.jdbc.queryForObject("""
            SELECT COALESCE(sum(c.amount_cent),0) FROM bar_payroll_bill_components c
            JOIN bar_bills s ON s.id=c.source_bill_id JOIN bar_bills b ON b.id=c.collection_bill_id
            WHERE s.order_id=? AND c.component_type='service_fee' AND b.settlement_status<>'void'
            """,Long.class,order);
        return Math.max(0L,MoneyRounding.bpsOf(base,chargeRateBps(chargeRule(origin(order))))-charged);
    }
    /** 这张订单在各张在收账单里的商品额（服务费不随拆单走，拆出去的仍由原单收）。 */
    private long collected(String order) {
        return covered(order).values().stream().mapToLong(Long::longValue).sum();
    }
    /**
     * 第 1191 条（BSM:1065「该笔金额留在本台位账上」「以该笔留款抵付的部分不重复收款」）：服务费的消费基数＝在收的商品额 ＋ 退品留在台上不退的 − 拿留款抵的。
     * 账单级退款的留款不加：在收的商品额本来就没减它。
     * 第 745 条：事故免掉的商品不是还收着的消费，它那份服务费也冲掉了，要减；不减的话再退品、驳回撤单会把免掉的服务费又收回来。
     */
    private long feeBase(String order) {
        Map<String,Long> covered=covered(order);
        long waived=covered.keySet().stream().mapToLong(bill->p.jdbc.queryForObject("""
            SELECT COALESCE(sum(CASE WHEN jsonb_exists(a.snapshot_json,'goods_by_source') THEN (a.snapshot_json->'goods_by_source'->>s.id)::bigint
                                     WHEN a.bill_id=s.id THEN a.amount_cent-(a.snapshot_json->>'service_fee_cent')::bigint END),0)
            FROM bar_collection_adjustments(?) a CROSS JOIN bar_bills s
            WHERE s.order_id=? AND a.status='applied' AND a.snapshot_json->>'circumstance' IS NOT NULL
            """,Long.class,bill,order)).sum();
        return covered.values().stream().mapToLong(Long::longValue).sum()-waived+p.jdbc.queryForObject("""
            SELECT COALESCE(sum(CASE WHEN a.adjustment_type='min_spend_retained_applied' THEN -a.amount_cent
                                     WHEN starts_with(a.id,'bill_adjustment_void_') THEN a.amount_cent ELSE 0 END),0)
            FROM bar_bill_adjustments a JOIN bar_bills b ON b.id=a.bill_id
            WHERE b.order_id=? AND a.status='applied' AND a.adjustment_type IN ('min_spend_retained','min_spend_retained_applied')
            """,Long.class,order);
    }
    /** 一张收款账单替一张客人原账单收着的服务费。 */
    record FeeHeld(String collection,String source,long cent) {}
    /** 这张订单现在还收着的服务费，已登记的账单级退款不算。一张原账单的服务费总在同一张收款账单上，合单时一起改。 */
    List<FeeHeld> feeHeld(String order) {
        return p.jdbc.query("""
            SELECT c.collection_bill_id,c.source_bill_id,sum(c.amount_cent)-COALESCE((SELECT sum(r.amount_cent) FROM bar_payroll_refund_lines r
                WHERE r.source_bill_id=c.source_bill_id AND r.component_type='service_fee'),0) held
            FROM bar_payroll_bill_components c JOIN bar_bills s ON s.id=c.source_bill_id JOIN bar_bills b ON b.id=c.collection_bill_id
            WHERE s.order_id=? AND c.component_type='service_fee' AND b.settlement_status<>'void'
            GROUP BY c.collection_bill_id,c.source_bill_id ORDER BY c.source_bill_id
            """,(rs,n)->new FeeHeld(rs.getString(1),rs.getString(2),rs.getLong(3)),order).stream().filter(h->h.cent()>0).toList();
    }
    /** 第 1191 条（BSM:1071「按订单最终保留收入重新计算并冲回差额」）：再退掉 goods 的商品以后，多收着多少服务费。收过的才退，不看现在是什么台位。 */
    long feeExcess(String order,long goods) {
        long held=feeHeld(order).stream().mapToLong(FeeHeld::cent).sum();
        // 没收过的先返回：散台、吧台直点没有服务来源，取费率会报错。
        if(held==0)return 0L;
        // feeHeld 已减掉账单级退款退的服务费，同一笔退的商品也不算剩下的消费。
        long refunded=p.jdbc.queryForObject("""
            SELECT COALESCE(sum(COALESCE(r.goods_cent,r.amount_cent)),0) FROM bar_payroll_refund_lines r
            JOIN bar_bills s ON s.id=r.source_bill_id JOIN bar_bills b ON b.id=r.collection_bill_id
            WHERE s.order_id=? AND r.component_type='goods' AND b.settlement_status<>'void'
            """,Long.class,order);
        return Math.max(0L,held-MoneyRounding.bpsOf(Math.max(0L,feeBase(order)-refunded-goods),chargeRateBps(chargeRule(origin(order)))));
    }
    /**
     * 退品、事故免单退回（负）或驳回加回（正）的服务费，另记一条、不改原来那条；场次、规则和人员快照照抄原来那条，月结按它们分。
     * 退回时逐张原账单扣到 0 为止：哪张净额成了负数，整店月结都办不了。
     */
    void moveServiceFee(String order,String collection,long cent,String event) {
        Map<String,Long> parts=new LinkedHashMap<>();
        if(cent>0)parts.put(p.jdbc.queryForObject("""
            SELECT c.source_bill_id FROM bar_payroll_bill_components c JOIN bar_bills s ON s.id=c.source_bill_id
            WHERE s.order_id=? AND c.collection_bill_id=? AND c.component_type='service_fee' AND c.amount_cent>0 ORDER BY c.created_at DESC,c.id DESC LIMIT 1
            """,String.class,order,collection),cent);
        long rest=-cent;
        for(var held:feeHeld(order)) {
            long cut=held.collection().equals(collection)?Math.min(rest,held.cent()):0L;
            if(cut<=0)continue;
            parts.put(held.source(),-cut);rest-=cut;
        }
        parts.forEach((source,part)->p.jdbc.update("""
            INSERT INTO bar_payroll_bill_components(id,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,component_type,amount_cent,
              original_base_cent,charge_rule_id,source_event_id,source_snapshot,collection_bill_id)
            SELECT ?,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,component_type,?,original_base_cent,charge_rule_id,?,source_snapshot,collection_bill_id
            FROM bar_payroll_bill_components WHERE source_bill_id=? AND collection_bill_id=? AND component_type='service_fee' AND amount_cent>0
            ORDER BY created_at DESC,id DESC LIMIT 1
            """,id("bpc"),part,eventKey(event+":"+source),source,collection));
    }
    /** 第 745 条：随事故免单冲掉的服务费＝这张收款账单还收着的服务费×免掉的÷免单前的应付，逐张原账单冲；返回合计，不会比免掉的多（用过券的应付可能比服务费还少）。 */
    long waiveServiceFee(BarBillRecord bill,long waived,String event) {
        long total=0;
        for(String order:p.jdbc.queryForList("SELECT DISTINCT s.order_id FROM bar_payroll_bill_components c JOIN bar_bills s ON s.id=c.source_bill_id"
                +" WHERE c.collection_bill_id=? AND c.component_type='service_fee' ORDER BY s.order_id",String.class,bill.id())) {
            long cut=Math.min(waived-total,feeHeld(order).stream().filter(held->held.collection().equals(bill.id()))
                .mapToLong(held->MoneyRounding.prorate(held.cent(),waived,bill.payableAmountCent())).sum());
            moveServiceFee(order,bill.id(),-cut,event);
            total+=cut;
        }
        return total;
    }
    /**
     * 第 1108 条：这张订单的消费，还在收的各张账单各收着多少（按开单先后）。没付、挂账、异常待处置的都还在收。
     * ＝在那张账单里占的商品额 − 这张订单的撤单从它（含并进来的）身上减掉的 ＋ 驳回撤单加回的，按撤单键认（一次退品可以减几张，第 1170 条）；
     * 应付不够减的按快照里的商品额；免单、用券、账单级退款是定下来不收的，不减。
     */
    Map<String,Long> covered(String order) {
        Map<String,Long> covered=new LinkedHashMap<>();
        p.jdbc.queryForList("""
            WITH collecting(id) AS (
                SELECT l.collection_bill_id FROM bar_bills s JOIN bar_payroll_collection_links l ON l.source_bill_id=s.id AND l.active WHERE s.order_id=?
                UNION SELECT b.id FROM bar_bills b WHERE b.order_id=?
                  AND NOT EXISTS (SELECT 1 FROM bar_payroll_collection_links l WHERE l.collection_bill_id=b.id AND l.active))
            SELECT b.id,b.order_id,b.subtotal_amount_cent,
              (SELECT COALESCE(sum(COALESCE((a.snapshot_json->>'returned_goods_cent')::bigint,a.amount_cent)
                    *CASE WHEN a.adjustment_type IN ('waiver_reversal','refund_reversal') THEN -1 ELSE 1 END),0)
                 FROM bar_collection_adjustments(b.id) a WHERE a.status='applied' AND starts_with(a.id,'bill_adjustment_void_')
                  AND EXISTS (SELECT 1 FROM bar_order_item_voids v WHERE v.order_id=?
                    AND (a.idempotency_key=v.idempotency_key OR starts_with(a.idempotency_key,v.idempotency_key||':')))) returned_cent
            FROM collecting c JOIN bar_bills b ON b.id=c.id WHERE b.settlement_status NOT IN ('void','merged') ORDER BY b.created_at,b.id
            """,order,order,order).forEach(b->covered.put((String)b.get("id"),Math.max(0L,
                goods((String)b.get("id"),(String)b.get("order_id"),(long)b.get("subtotal_amount_cent"),order)-((Number)b.get("returned_cent")).longValue())));
        return covered;
    }
    /** 第 1108 条：这张订单还有消费没有账单在收，或作废过的账单带走的服务费还没补上。 */
    boolean uncollected(BarOrderRecord order) {
        long covered=collected(order.id());
        return p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_order_items WHERE order_id=? AND NOT voided",Long.class,order.id())>covered
            || p.jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM bar_bills s LEFT JOIN bar_payroll_collection_links l ON l.source_bill_id=s.id AND l.active
                    LEFT JOIN bar_bills c ON c.id=l.collection_bill_id WHERE s.order_id=? AND 'void' IN (s.settlement_status,c.settlement_status))
                """,Boolean.class,order.id()) && chargeDue(order.id(),order.tableId(),feeBase(order.id()))>0;
    }
    /** 第 1168 条（BSM:1063「该台位优惠后的应付款已全部结清」）：还有没结清、欠着钱的账单收着这张订单的商品、服务费、小费、低消补足或留款；账单上只剩别桌的钱不算。 */
    boolean owed(String order) {
        return covered(order).entrySet().stream().anyMatch(bill->p.jdbc.queryForObject("""
            SELECT b.settlement_status<>'settled' AND b.payable_amount_cent+b.tip_amount_cent>b.paid_amount_cent AND (?>0
              OR EXISTS (SELECT 1 FROM bar_payroll_bill_components c JOIN bar_bills s ON s.id=c.source_bill_id WHERE c.collection_bill_id=b.id AND s.order_id=?)
              OR EXISTS (SELECT 1 FROM bar_collection_adjustments(b.id) a JOIN bar_bills s ON s.id=a.bill_id
                WHERE s.order_id=? AND a.status='applied' AND a.adjustment_type IN ('min_spend_top_up','min_spend_retained')))
            FROM bar_bills b WHERE b.id=?
            """,Boolean.class,bill.getValue(),order,order,bill.getKey()));
    }
    /** 第 1168 条（BSM:1025「酒水必须先完成付款才能出品上台」）：这张订单付清了——都有账单在收、至少结清过一张（免到 0 的也要结账关单）、没有还欠着的。 */
    boolean paid(BarOrderRecord order) {
        return !uncollected(order) && !owed(order.id()) && covered(order.id()).keySet().stream()
            .anyMatch(bill->p.jdbc.queryForObject("SELECT settlement_status='settled' FROM bar_bills WHERE id=?",Boolean.class,bill));
    }
    /** 一张收款账单的商品额里，这张订单占多少。 */
    private long goods(String bill,String billOrder,long subtotal,String order) {
        var own=p.jdbc.queryForList("SELECT id FROM bar_bills WHERE order_id=?",String.class,order);
        return shares(bill,billOrder,subtotal).entrySet().stream().filter(s->own.contains(s.getKey())).mapToLong(Map.Entry::getValue).sum();
    }
    private Optional<BarPayrollRequests.Rule> chargeRule(Origin source) {
        return rules.find("charge",source.project(),source.merchant(),source.date());
    }
    /** 第 1059 条 1059-R1（BSM:1077「出厂默认 10%」）：没有已批准的收费规则按出厂比例收，分项的规则编号留空。 */
    private static int chargeRateBps(Optional<BarPayrollRequests.Rule> rule) {
        return rule.map(r->r.values().rateBps()).orElse(BarPayrollRuleService.FACTORY_CHARGE_RATE_BPS);
    }
    /** from 是客人原账单，管哪一桌、哪天、按哪条规则；collection 是收这笔钱的账单，没合过单的就是同一张。 */
    void recordComponent(BarBillRecord from,BarBillRecord collection,String type,long amount,String event) {
        event=eventKey(event);
        if(amount<=0)throw invalid("服务收入必须为正数");
        var source=origin(from.orderId());
        String ruleId=null;
        long base="tip".equals(type)?amount:feeBase(from.orderId());
        if("service_fee".equals(type)) {
            ruleId=chargeRule(source).map(BarPayrollRequests.Rule::id).orElse(null);
            if(amount!=chargeDue(from.orderId(),from.tableId(),base))
                throw conflict("BAR_SERVICE_FEE_RULE_MISMATCH","服务费须等于折前消费乘已批准费率，不得任意重复加收");
        }
        if(base<=0)throw conflict("BAR_PAYROLL_BASE_REQUIRED","须先明确该收入的真实消费基数");
        p.jdbc.update("INSERT INTO bar_payroll_bill_components(id,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,component_type,amount_cent,original_base_cent,charge_rule_id,source_event_id,source_snapshot,collection_bill_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)",
            id("bpc"),from.id(),source.session(),source.table(),source.project(),source.merchant(),source.date(),type,amount,base,ruleId,event,p.encode(crewSnapshot(source)),collection.id());
        link(from.id(),collection.id());
    }
    private List<Map<String,Object>> crewSnapshot(Origin origin) {
        return p.jdbc.queryForList("""
            SELECT s.id shift_id,s.user_id,p.company_id payer_company_id
            FROM staff_shift_schedules s JOIN bar_tables t ON t.id=?
            JOIN bar_table_sessions session ON session.id=?
            JOIN LATERAL (SELECT company_id FROM staff_profiles WHERE user_id=s.user_id ORDER BY created_at DESC LIMIT 1) p ON true
            WHERE s.start_at<COALESCE(session.closed_at,clock_timestamp()) AND s.end_at>session.opened_at
                AND s.point_space_ids @> jsonb_build_array(t.space_id)
            ORDER BY s.id
            """,origin.table(),origin.session());
    }
    void recordTip(BarBillRecord collection,String sourceBillId,long amount,String event,BarRepository bars) {
        List<String> sources=sourceBills(collection.id());
        String selected=sourceBillId;
        if(selected==null) {
            if(sources.size()>1)throw conflict("BAR_TIP_SOURCE_REQUIRED","合单后新增小费须选择客人原账单，不能全归主台");
            selected=sources.isEmpty()?collection.id():sources.getFirst();
        }
        if(!selected.equals(collection.id()) && !sources.contains(selected))throw invalid("小费原账单不属于本收款账单");
        var source=bars.findBillById(selected).orElseThrow(()->invalid("小费原账单不存在"));
        recordComponent(source,collection,"tip",amount,event);
    }
    void validateCashCollection(BarBillRecord bill,long amount) {
        long cash=p.jdbc.queryForObject("SELECT COALESCE(sum(settlement_amount_cent),0) FROM bar_bill_settlements WHERE bill_id=? AND settle_channel='cash' AND NOT reversed",Long.class,bill.id());
        if(Math.addExact(cash,amount)>bill.payableAmountCent())
            throw conflict("BAR_CASH_TIP_DIRECT_TO_STAFF","现金收款不能包含公司代收小费；现金小费由客人直接交给服务人员");
    }
    /** amount 是拆出去的应付，goods 是它折前的商品额。 */
    void validateSplit(BarBillRecord bill,long amount,long goods) {
        long fees=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_bill_components WHERE collection_bill_id=? AND component_type='service_fee'",Long.class,bill.id());
        if(amount>bill.payableAmountCent()-fees || goods>bill.subtotalAmountCent())
            throw conflict("BAR_SPLIT_GOODS_EXCEEDED","拆单只拆商品消费，服务费及小费保留原收款账单；不能拆超商品应付");
    }
    /** 拆单：各桌拿走多少见 {@link BarBillStanding#split}。original 是拆之前的账单。 */
    void recordSplit(BarBillRecord original,String generated,Map<String,Long> taken) {
        ensureCollection(original.id());
        Map<String,Long> left=shares(original);
        taken.forEach((source,cent)->left.merge(source,-cent,Long::sum));
        saveShares(original.id(),left);saveShares(generated,taken);
    }
    /** 合单：primary、secondary 都是合并之前的账单。 */
    void recordMerge(BarBillRecord primary,BarBillRecord secondary) {
        ensureCollection(primary.id());ensureCollection(secondary.id());
        Map<String,Long> all=shares(primary);
        shares(secondary).forEach((source,cent)->all.merge(source,cent,Long::sum));
        saveShares(primary.id(),all);
        p.jdbc.update("UPDATE bar_payroll_collection_links SET active=false WHERE collection_bill_id=?",secondary.id());
        p.jdbc.update("UPDATE bar_payroll_bill_components SET collection_bill_id=? WHERE collection_bill_id=?",primary.id(),secondary.id());
    }
    /**
     * 第 1106 条（BSM:1080「依据各付款客人各自所属的台位分别确定」）：各张客人原账单在这张收款账单里占的商品小计，自己那桌在前、其余按开单先后，合计等于账单小计。
     * 没记金额的（只有一张原账单，或记金额以前合的单）拿剩下的；都记了还有剩的归账单自己。
     */
    Map<String,Long> shares(BarBillRecord bill) {
        return shares(bill.id(),bill.orderId(),bill.subtotalAmountCent());
    }
    private Map<String,Long> shares(String bill,String order,long subtotal) {
        Map<String,Long> shares=new LinkedHashMap<>();
        p.jdbc.query("""
            SELECT l.source_bill_id,l.goods_cent FROM bar_payroll_collection_links l JOIN bar_bills b ON b.id=l.source_bill_id
            WHERE l.collection_bill_id=? AND l.active ORDER BY (b.order_id=?) DESC,b.created_at,b.id
            """,(org.springframework.jdbc.core.RowCallbackHandler)rs->shares.put(rs.getString(1),rs.getObject(2,Long.class)),bill,order);
        long rest=subtotal-shares.values().stream().filter(Objects::nonNull).mapToLong(Long::longValue).sum();
        for(var share:shares.entrySet())if(share.getValue()==null){share.setValue(Math.max(0L,rest));rest=0;}
        if(rest>0||shares.isEmpty())shares.merge(bill,Math.max(0L,rest),Long::sum);
        return shares;
    }
    void saveShares(String collection,Map<String,Long> shares) {
        shares.forEach((source,cent)->{
            link(source,collection);
            p.jdbc.update("UPDATE bar_payroll_collection_links SET goods_cent=? WHERE source_bill_id=? AND collection_bill_id=?",
                shares.size()==1?null:cent,source,collection);
        });
    }
    /** 第 1122 条：收款账单的优惠里，记在各原账单名下的那份（原账单 → 分）。 */
    Map<String,Long> discounts(String collection) {
        Map<String,Long> discounts=new LinkedHashMap<>();
        p.jdbc.query("SELECT source_bill_id,discount_cent FROM bar_payroll_collection_links WHERE collection_bill_id=? AND active",
            (org.springframework.jdbc.core.RowCallbackHandler)rs->discounts.put(rs.getString(1),rs.getLong(2)),collection);
        return discounts;
    }
    void saveDiscounts(String collection,Map<String,Long> discounts) {
        discounts.forEach((source,cent)->p.jdbc.update("UPDATE bar_payroll_collection_links SET discount_cent=? WHERE source_bill_id=? AND collection_bill_id=?",
            Math.max(0L,cent),source,collection));
    }
    private void ensureCollection(String bill) {
        if(p.jdbc.queryForObject("SELECT count(*) FROM bar_payroll_collection_links WHERE collection_bill_id=? AND active",Integer.class,bill)==0)link(bill,bill);
    }
    private List<String> sourceBills(String collection) {
        return p.jdbc.queryForList("SELECT source_bill_id FROM bar_payroll_collection_links WHERE collection_bill_id=? AND active ORDER BY source_bill_id",String.class,collection);
    }
    private void link(String source,String collection) {
        p.jdbc.update("INSERT INTO bar_payroll_collection_links(source_bill_id,collection_bill_id,active) VALUES(?,?,true) ON CONFLICT(source_bill_id,collection_bill_id) DO UPDATE SET active=true",source,collection);
    }
}
