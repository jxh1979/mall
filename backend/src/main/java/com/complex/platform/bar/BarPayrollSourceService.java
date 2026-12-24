package com.complex.platform.bar;

// 文件版本：V0.03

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
    /** 这张账单还该收多少服务费。 */
    long requiredCharge(BarBillRecord bill) {
        return chargeDue(bill.orderId(),bill.tableId(),chargeBase(bill));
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
    /** 服务费的消费基数：账单里本订单的商品额，加本订单在别的在收账单里的（服务费不随拆单走，拆出去的仍由原单收）。 */
    private long chargeBase(BarBillRecord bill) {
        return goods(bill.id(),bill.orderId(),bill.subtotalAmountCent(),bill.orderId())
            +covered(bill.orderId()).entrySet().stream().filter(c->!c.getKey().equals(bill.id())).mapToLong(Map.Entry::getValue).sum();
    }
    /**
     * 第 1108 条：这张订单的消费，还在收的各张账单各收着多少（按开单先后）。没付、挂账、异常待处置的都还在收。
     * ＝在那张账单里占的商品额 − 记在它（含并进来的）上的撤单 ＋ 它结清后才驳回、另挂应收的撤单（开单时没算进商品额）；免单、用券、账单级退款是定下来不收的，不减。
     */
    Map<String,Long> covered(String order) {
        Map<String,Long> covered=new LinkedHashMap<>();
        p.jdbc.queryForList("""
            WITH RECURSIVE collecting(id) AS (
                SELECT l.collection_bill_id FROM bar_bills s JOIN bar_payroll_collection_links l ON l.source_bill_id=s.id AND l.active WHERE s.order_id=?
                UNION SELECT b.id FROM bar_bills b WHERE b.order_id=?
                  AND NOT EXISTS (SELECT 1 FROM bar_payroll_collection_links l WHERE l.collection_bill_id=b.id AND l.active)),
            family(collection,id) AS (
                SELECT id,id FROM collecting
                UNION SELECT f.collection,o.secondary_bill_id FROM bar_bill_operations o JOIN family f ON f.id=o.primary_bill_id WHERE o.operation_type='merge')
            SELECT b.id,b.order_id,b.subtotal_amount_cent,
              (SELECT COALESCE(sum(v.amount_cent),0) FROM bar_order_item_voids v JOIN family f ON f.id=v.bill_id
                WHERE f.collection=b.id AND v.order_id=? AND v.effects_applied_at IS NOT NULL AND v.status<>'rejected') voided_cent,
              (SELECT COALESCE(sum(v.amount_cent),0) FROM bar_order_item_voids v JOIN family f ON f.id=v.bill_id
                 JOIN bar_bill_adjustments r ON r.bill_id=v.bill_id AND r.adjustment_type='refund_reversal' AND r.idempotency_key=v.idempotency_key||':void_reject'
                WHERE f.collection=b.id AND v.order_id=? AND v.status='rejected'
                  AND NOT EXISTS (SELECT 1 FROM bar_bill_adjustments a JOIN family g ON g.id=a.bill_id WHERE g.collection=b.id AND a.id=v.bill_adjustment_id)) restored_cent
            FROM collecting c JOIN bar_bills b ON b.id=c.id WHERE b.settlement_status NOT IN ('void','merged') ORDER BY b.created_at,b.id
            """,order,order,order,order).forEach(b->covered.put((String)b.get("id"),Math.max(0L,
                goods((String)b.get("id"),(String)b.get("order_id"),(long)b.get("subtotal_amount_cent"),order)
                    -((Number)b.get("voided_cent")).longValue()+((Number)b.get("restored_cent")).longValue())));
        return covered;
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
    void recordComponent(BarBillRecord bill,String type,long amount,String event) {
        event=eventKey(event);
        if(amount<=0)throw invalid("服务收入必须为正数");
        var source=origin(bill.orderId());
        String ruleId=null;
        long base="tip".equals(type)?amount:chargeBase(bill);
        if("service_fee".equals(type)) {
            ruleId=chargeRule(source).map(BarPayrollRequests.Rule::id).orElse(null);
            if(amount!=chargeDue(bill.orderId(),bill.tableId(),base))
                throw conflict("BAR_SERVICE_FEE_RULE_MISMATCH","服务费须等于折前消费乘已批准费率，不得任意重复加收");
        }
        if(base<=0)throw conflict("BAR_PAYROLL_BASE_REQUIRED","须先明确该收入的真实消费基数");
        p.jdbc.update("INSERT INTO bar_payroll_bill_components(id,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,component_type,amount_cent,original_base_cent,charge_rule_id,source_event_id,source_snapshot,collection_bill_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)",
            id("bpc"),bill.id(),source.session(),source.table(),source.project(),source.merchant(),source.date(),type,amount,base,ruleId,event,p.encode(crewSnapshot(source)),bill.id());
        link(bill.id(),bill.id());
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
        boolean collectsItself=sourceBills(selected).contains(selected);
        recordComponent(source,"tip",amount,event);
        if(!selected.equals(collection.id())) {
            // recordComponent 会把原账单连到它自己；它本来就还在收自己那份的（拆单），这条关联要留着。
            if(!collectsItself)p.jdbc.update("UPDATE bar_payroll_collection_links SET active=false WHERE source_bill_id=? AND collection_bill_id=?",selected,selected);
            link(selected,collection.id());
            p.jdbc.update("UPDATE bar_payroll_bill_components SET collection_bill_id=? WHERE source_event_id=?",collection.id(),eventKey(event));
        }
    }
    void validateCashCollection(BarBillRecord bill,long amount) {
        long cash=p.jdbc.queryForObject("SELECT COALESCE(sum(settlement_amount_cent),0) FROM bar_bill_settlements WHERE bill_id=? AND settle_channel='cash' AND NOT reversed",Long.class,bill.id());
        if(Math.addExact(cash,amount)>bill.payableAmountCent())
            throw conflict("BAR_CASH_TIP_DIRECT_TO_STAFF","现金收款不能包含公司代收小费；现金小费由客人直接交给服务人员");
    }
    void validateSplit(BarBillRecord bill,long amount) {
        long fees=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_bill_components WHERE collection_bill_id=? AND component_type='service_fee'",Long.class,bill.id());
        if(amount>bill.payableAmountCent()-fees || amount>bill.subtotalAmountCent())
            throw conflict("BAR_SPLIT_GOODS_EXCEEDED","拆单只拆商品消费，服务费及小费保留原收款账单；不能拆超商品应付");
    }
    /** 拆单：先拿自己那桌、再按开单先后拿别桌，每桌先拿扣掉减免和赠品成本以后的净额（nets），都不够再拿剩下的份额。original 是拆之前的账单。 */
    void recordSplit(BarBillRecord original,String generated,long amount,Map<String,Long> nets) {
        ensureCollection(original.id());
        Map<String,Long> left=shares(original),taken=new LinkedHashMap<>();
        long rest=amount;
        for(boolean net:new boolean[]{true,false})for(var share:left.entrySet()) {
            long cut=Math.min(rest,net?Math.min(share.getValue(),Math.max(0L,nets.getOrDefault(share.getKey(),0L))):share.getValue());
            if(cut<=0)continue;
            share.setValue(share.getValue()-cut);taken.merge(share.getKey(),cut,Long::sum);rest-=cut;
        }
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
