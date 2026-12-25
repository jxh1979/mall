package com.complex.platform.bar;

// 文件版本：V0.11

import static com.complex.platform.bar.BarPayrollSupport.*;
import com.complex.platform.bar.BarBillAdjustmentRequest.RefundLine;
import com.complex.platform.common.money.MoneyRounding;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import org.springframework.stereotype.Service;

/** B01：真实原账单和分项经原退款审批核实；不从总退款猜比例。 */
@Service
public class BarPayrollRefundService {
    private final BarPayrollSupport p;
    BarPayrollRefundService(BarPayrollSupport p){this.p=p;}
    /** netGoodsCent＝这张原账单现在的净商品额（{@link BarBillingService#orderNets}），退款页按它算服务费一并退多少。 */
    public record RefundSource(String sourceBillId,String tableId,Long remainingGoodsCent,long netGoodsCent,long remainingServiceFeeCent,long remainingTipCent) {}
    public record PriorLine(String adjustmentId,String sourceBillId,String componentType,long amountCent,String paymentStatus) {}
    /** 第十八批 AZ 段 284-R1（BSM:1064「该笔金额留在本台位账上」「因退品形成的留款在原台位账单中分别记录留款金额」）：retainedGoodsCent＝本账单已留在台位账上的商品额（打折前的价），剩余可退已扣掉它的实付。 */
    public record RefundContext(String billId,long remainingGoodsAndServiceFeeCent,long remainingTipCent,List<RefundSource> sources,List<PriorLine> priorLines,long retainedGoodsCent) {}
    public RefundContext context(String billId,Function<String,Map<String,Long>> orderNets,ToLongFunction<String> keptPaid) {
        var bill=p.jdbc.queryForMap("SELECT * FROM bar_bills WHERE id=?",billId);
        var scope=p.tableScope((String)bill.get("table_id"));
        p.requireReadScope(scope.project(),scope.merchant(),"bar.bill.refund");
        p.auth.requirePermission("bar.bill.adjust");
        var ids=p.jdbc.queryForList("SELECT source_bill_id FROM bar_payroll_collection_links WHERE collection_bill_id=? AND active ORDER BY source_bill_id",String.class,billId);
        if(ids.isEmpty())ids=List.of(billId);
        long kept=keptPaid.applyAsLong(billId);
        var nets=orderNets.apply(billId);
        List<RefundSource> sources=new ArrayList<>();
        for(String source:ids) {
            String table=p.jdbc.queryForObject("SELECT table_id FROM bar_bills WHERE id=?",String.class,source);
            long fee=remaining(source,"service_fee",billId),tip=remaining(source,"tip",billId);
            Long goods=ids.size()==1 ? Math.max(0L,((Number)bill.get("payable_amount_cent")).longValue()-fee-kept) : null;
            sources.add(new RefundSource(source,table,goods,nets.getOrDefault(source,0L),fee,tip));
        }
        var prior=p.jdbc.query("""
            SELECT r.*,CASE WHEN r.ar_ap_item_id IS NULL OR (SELECT COALESCE(sum(p.amount_cent),0) FROM ar_ap_payments p WHERE p.ar_ap_item_id=r.ar_ap_item_id)
              >=(SELECT COALESCE(sum(i.amount_cent),0) FROM ar_ap_items i WHERE i.id=r.ar_ap_item_id)
              THEN 'paid' ELSE 'pending' END payment_status
            FROM bar_payroll_refund_lines r JOIN bar_bill_adjustments a ON a.id=r.adjustment_id
            WHERE r.collection_bill_id=? ORDER BY r.created_at,r.id
            """,(rs,n)->new PriorLine(rs.getString("adjustment_id"),rs.getString("source_bill_id"),rs.getString("component_type"),rs.getLong("amount_cent"),rs.getString("payment_status")),billId);
        return new RefundContext(billId,Math.max(0L,((Number)bill.get("payable_amount_cent")).longValue()-kept),((Number)bill.get("tip_amount_cent")).longValue(),sources,prior,retained(billId).values().stream().mapToLong(Long::longValue).sum());
    }
    /** 284-R1：本账单已留在台位账上的商品额，按记在名下的原账单分、打折前的价（账单级与退品路径两种留款都不减应付；已被别的账单抵用的同样不能再退）；合进来的各桌留款也在内（第 1107 条）。 */
    Map<String,Long> retained(String billId) {
        Map<String,Long> retained=new LinkedHashMap<>();
        p.jdbc.query("SELECT bill_id,sum(amount_cent) FROM bar_collection_adjustments(?) WHERE adjustment_type='min_spend_retained' AND status='applied' GROUP BY bill_id",
            (org.springframework.jdbc.core.RowCallbackHandler)rs->retained.put(rs.getString(1),rs.getLong(2)),billId);
        return retained;
    }
    /** 收款账单应付里的商品钱：去掉没退的服务费。 */
    long netGoods(BarBillRecord collection) {
        long remainingFee=p.jdbc.queryForObject("""
            SELECT COALESCE((SELECT sum(amount_cent) FROM bar_payroll_bill_components WHERE collection_bill_id=? AND component_type='service_fee'),0)
              - COALESCE((SELECT sum(amount_cent) FROM bar_payroll_refund_lines WHERE collection_bill_id=? AND component_type='service_fee'),0)
            """,Long.class,collection.id(),collection.id());
        return collection.payableAmountCent()-remainingFee;
    }
    private long remaining(String source,String type,String collection) {
        long original=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_bill_components WHERE source_bill_id=? AND component_type=? AND collection_bill_id=?",Long.class,source,type,collection);
        long reserved=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_refund_lines WHERE source_bill_id=? AND component_type=? AND collection_bill_id=?",Long.class,source,type,collection);
        return Math.max(0L,original-reserved);
    }
    /** keptPaid 是留在台位账上的那部分客人实付了多少，不能再退。 */
    List<RefundLine> validate(BarBillRecord collection,List<RefundLine> requested,long total,long keptPaid) {
        var sourceIds=p.jdbc.queryForList("SELECT source_bill_id FROM bar_payroll_collection_links WHERE collection_bill_id=? AND active ORDER BY source_bill_id",String.class,collection.id());
        if(sourceIds.isEmpty())sourceIds=List.of(collection.id());
        List<RefundLine> lines=requested==null?List.of():List.copyOf(requested);
        // 旧单若只有一份商品且从未涉及服务费或小费，分项唯一，不引入任何比例或归属判断。
        if(lines.isEmpty() && sourceIds.size()==1 && collection.tipAmountCent()==0
                && p.jdbc.queryForObject("SELECT count(*) FROM bar_bill_adjustments WHERE bill_id=? AND adjustment_type='service_fee'",Integer.class,collection.id())==0
                && p.jdbc.queryForObject("SELECT count(*) FROM bar_payroll_bill_components WHERE source_bill_id=?",Integer.class,sourceIds.getFirst())==0)
            lines=List.of(new RefundLine(sourceIds.getFirst(),"goods",total));
        if(lines.isEmpty())throw conflict("BAR_REFUND_BREAKDOWN_REQUIRED","请明确实际原账单及商品、服务费、小费退款明细");
        Set<String> unique=new HashSet<>();long sum=0;
        for(var line:lines) {
            if(line==null || !sourceIds.contains(line.sourceBillId()) || line.componentType()==null || !Set.of("goods","service_fee","tip").contains(line.componentType()) || line.amountCent()<=0
                    || !unique.add(line.sourceBillId()+":"+line.componentType()))throw invalid("退款来源须属于本收款账单，分项不得重复且金额须为正数");
            sum=Math.addExact(sum,line.amountCent());
            if(!"goods".equals(line.componentType())) {
                p.lock("refund-source:"+line.sourceBillId());
                long original=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_bill_components WHERE source_bill_id=? AND component_type=? AND collection_bill_id=?",Long.class,line.sourceBillId(),line.componentType(),collection.id());
                long reserved=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_refund_lines WHERE source_bill_id=? AND component_type=? AND collection_bill_id=?",Long.class,line.sourceBillId(),line.componentType(),collection.id());
                if(Math.addExact(reserved,line.amountCent())>original)throw conflict("BAR_REFUND_COMPONENT_EXCEEDED","该原账单分项退款累计超过原收费；处理中退款同样占用原额度");
                if(p.jdbc.queryForObject("""
                    SELECT count(*) FROM bar_payroll_allocations b JOIN staff_payroll_statement_lines l
                    ON l.source_type='bar_payroll_allocation' AND split_part(l.source_id,'#',1)=b.id
                    JOIN ar_ap_items a ON a.source_type='staff_payroll' AND a.source_id=l.statement_id
                    WHERE b.source_bill_ids @> ?::jsonb AND a.paid_amount_cent>0
                    """,Integer.class,p.encode(List.of(line.sourceBillId())))>0)
                    throw conflict("BAR_SERVICE_INCOME_ALREADY_PAID","该服务收入已有实际工资清偿，不能按发放前退款流程办理");
            }
        }
        if(sum!=total)throw invalid("商品、服务费、小费各原账单退款明细合计必须等于本次实际退款额");
        long tip=lines.stream().filter(l->"tip".equals(l.componentType())).mapToLong(RefundLine::amountCent).sum();
        long goods=lines.stream().filter(l->"goods".equals(l.componentType())).mapToLong(RefundLine::amountCent).sum();
        // 284-R1：可退额扣除已留在台位账上的部分——同额重办或分次退款的留款合计不超过商品实收。
        if(tip>collection.tipAmountCent() || total-tip>collection.payableAmountCent()-keptPaid || goods>Math.max(0L,netGoods(collection)-keptPaid))
            throw invalid("退款分项超过账单尚可退的小费、服务费或商品金额，不能改名挪用其他分项额度");
        return lines;
    }
    /** 退掉 goods 的商品，这张原账单至少要一并退多少服务费（BSM:1071「按订单最终保留收入重新计算并冲回差额」）；没收过、已退光的为 0。 */
    private long feeDue(String source,String collection,long goods,Map<String,Long> nets) {
        if(goods<=0)return 0L;
        long held=remaining(source,"service_fee",collection),net=nets.getOrDefault(source,0L);
        return net<=goods?held:MoneyRounding.prorate(held,goods,net);
    }
    /** 服务费退少了，员工月结会多发、客人会少退；多退照旧允许。 */
    void requireFee(String collection,List<RefundLine> lines,Map<String,Long> nets) {
        for(var goods:lines)if("goods".equals(goods.componentType())) {
            long due=feeDue(goods.sourceBillId(),collection,goods.amountCent(),nets);
            long fee=lines.stream().filter(l->"service_fee".equals(l.componentType())&&l.sourceBillId().equals(goods.sourceBillId())).mapToLong(RefundLine::amountCent).sum();
            if(fee<due)throw conflict("BAR_REFUND_SERVICE_FEE_SHORT","退掉这些商品后，服务费至少要一并退 "+BigDecimal.valueOf(due,2).toPlainString()+" 元（原账单 "+goods.sourceBillId()+"）");
        }
    }
    /** 留款（retained 是它的实付）从对应原账单的商品分项扣掉，那张的服务费改按实际退的商品重算（BSM:1065：留在台上的商品没退，服务费也不退）；分项合计＝实际退款额。 */
    List<RefundLine> withoutRetained(String collection,List<RefundLine> lines,Map<String,Long> retained,Map<String,Long> nets) {
        Map<String,Long> goods=new HashMap<>();
        for(var l:lines)if("goods".equals(l.componentType())&&retained.containsKey(l.sourceBillId()))goods.put(l.sourceBillId(),l.amountCent()-retained.get(l.sourceBillId()));
        return lines.stream().map(l->"tip".equals(l.componentType())||!goods.containsKey(l.sourceBillId())?l:new RefundLine(l.sourceBillId(),l.componentType(),
            "goods".equals(l.componentType())?goods.get(l.sourceBillId()):feeDue(l.sourceBillId(),collection,goods.get(l.sourceBillId()),nets))).filter(l->l.amountCent()>0).toList();
    }
    /** goods 是各原账单退掉的商品打折前的价。 */
    void record(BarBillAdjustmentRecord adjustment,List<RefundLine> lines,Map<String,Long> goods) {
        for(var line:lines) {
            Long listed="goods".equals(line.componentType())?goods.get(line.sourceBillId()):null;
            p.jdbc.update("INSERT INTO bar_payroll_refund_lines(id,adjustment_id,collection_bill_id,source_bill_id,component_type,amount_cent,goods_cent,ar_ap_item_id) VALUES(?,?,?,?,?,?,?,?)",
                id("bprf"),adjustment.id(),adjustment.billId(),line.sourceBillId(),line.componentType(),line.amountCent(),
                listed==null||listed==line.amountCent()?null:listed,adjustment.arApItemId());
        }
    }
    /** 任一部分仍在退款中就保留未结；退款成功凭实际付款事实确认。第 719、1191 条：退品退了多少商品、多少服务费都记清了（服务费另有一条负数分项），不用再填分项、也不拖住月结。 */
    void requireResolved(String collectionBill) {
        var adjustments=p.jdbc.queryForList("SELECT id,amount_cent,ar_ap_item_id FROM bar_bill_adjustments WHERE bill_id=? AND adjustment_type='refund' AND NOT starts_with(id,'bill_adjustment_void_') ORDER BY id",collectionBill);
        for(var a:adjustments) {
            long expected=((Number)a.get("amount_cent")).longValue();
            long lines=p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM bar_payroll_refund_lines WHERE adjustment_id=?",Long.class,a.get("id"));
            if(lines!=expected)throw conflict("BAR_PAYROLL_REFUND_BREAKDOWN_REQUIRED","原退款尚未有经核实的完整分项明细");
            // TK-20-R2：退款中回冲到储值卡的部分即时到账、不挂应付；只有挂出的应付（金额=非储值渠道部分）须实际付成。
            Object itemId=a.get("ar_ap_item_id");
            long payable=itemId==null?0L:p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM ar_ap_items WHERE id=?",Long.class,itemId);
            long paid=itemId==null?0L:p.jdbc.queryForObject("SELECT COALESCE(sum(amount_cent),0) FROM ar_ap_payments WHERE ar_ap_item_id=?",Long.class,itemId);
            if(paid<payable)throw conflict("BAR_PAYROLL_REFUND_PENDING","退款尚未实际全部付成，不以退款申请时间认定成功");
        }
    }
    /** 已实际付成的分项退款；第十七批：收款账单已作废的不计（作废已按全额退款冲减分项，见 BarPayrollAllocationService）。 */
    long refunded(String source,String type) {
        return p.jdbc.queryForObject("""
            SELECT COALESCE(sum(r.amount_cent),0) FROM bar_payroll_refund_lines r
            JOIN bar_bill_adjustments a ON a.id=r.adjustment_id
            WHERE r.source_bill_id=? AND r.component_type=?
              AND NOT EXISTS(SELECT 1 FROM bar_bills v WHERE v.id=r.collection_bill_id AND v.settlement_status='void')
              AND (r.ar_ap_item_id IS NULL OR (SELECT COALESCE(sum(p.amount_cent),0) FROM ar_ap_payments p WHERE p.ar_ap_item_id=r.ar_ap_item_id)
                   >=(SELECT COALESCE(sum(i.amount_cent),0) FROM ar_ap_items i WHERE i.id=r.ar_ap_item_id))
            """,Long.class,source,type);
    }
}
