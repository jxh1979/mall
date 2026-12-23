package com.complex.platform.inventory;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.governance.review.*;
import java.util.*;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第 1049 条（BSM:1162）：退供批准后、交接前由申请人申请作废，经原审批线批准后放出数量；没批的退供与作废申请可撤回（规矩 48）。 */
@Service
public class PurchaseReturnVoidService {
    private static final String MANAGE="inventory.purchase_request.manage",ACTION="inventory.purchase_return",OBJECT="purchase_return";
    private final JdbcTemplate jdbc;
    private final PurchaseWorkflowService workflow;
    private final SupervisorReviewService reviews;
    private final AuthorizationService auth;
    public PurchaseReturnVoidService(JdbcTemplate jdbc,PurchaseWorkflowService workflow,SupervisorReviewService reviews,AuthorizationService auth){
        this.jdbc=jdbc;this.workflow=workflow;this.reviews=reviews;this.auth=auth;
    }
    @Transactional
    @GuardedAction(capability=MANAGE,objectType=OBJECT)
    public Map<String,Object> requestVoid(String id,PurchaseWorkflowRequests.ReturnVoid r){
        var initial=workflow.returnRow(id);var receipt=receipt(initial);
        // 核采购范围时就锁上了采购单，交接、审批都在它后面排队。
        workflow.scopedPurchase((String)receipt.get("purchase_id"),MANAGE);requireRequester(initial);if(r==null)throw invalid("请填写作废理由");
        return workflow.maskMoney(workflow.write("purchaseReturnVoid:"+id,r.idempotencyKey(),r,MANAGE,OBJECT,id,()->{
            var current=workflow.returnRow(id);
            if(!"approved".equals(current.get("status")))throw invalid("只有已批准、尚未交接的退供才能申请作废");
            if("pending_review".equals(current.get("void_status")))throw invalid("作废申请已在审批中");
            String reason=requireText(r.reason(),"reason");
            if(auth.isMasterAuthority(auth.currentActor())){
                // 规矩 3：最高权限不需任何人批准，提交即作废；上一次被驳回的作废审批单不再挂在本单上。
                jdbc.update("UPDATE purchase_returns SET status='voided',void_reason=?,void_review_id=NULL WHERE id=?",reason,id);
                return workflow.returnRow(id);
            }
            var original=workflow.readMap(reviews.findReview((String)current.get("review_id")).orElseThrow().reason());original.put("reason",reason);
            var review=reviews.evaluate(new SupervisorReviewEvaluateRequest(r.idempotencyKey()+":review",reason,List.of(),ACTION,OBJECT,id,
                    ((Number)current.get("confirmed_amount_cent")).longValue(),"申请作废这张已批准、尚未交接的退供\n"+workflow.json(original),
                    r.finalApproverId(),r.parallelLines(),r.beneficiaryId()));
            workflow.requireBlocked(review);
            jdbc.update("UPDATE purchase_returns SET void_reason=?,void_review_id=? WHERE id=?",reason,review.reviewId(),id);
            return workflow.returnRow(id);
        },Map.class),(String)receipt.get("project_id"));
    }
    @Transactional
    @GuardedAction(capability=MANAGE,objectType=OBJECT)
    public Map<String,Object> withdraw(String id,PurchaseWorkflowRequests.ReturnWithdraw r){
        var initial=workflow.returnRow(id);String review=openReview(initial);
        // 与审批通过同序：先锁复核单，再锁采购单（核采购范围时就锁上了），否则会互相等死。
        if(review!=null)jdbc.queryForList("SELECT review_id FROM supervisor_review_decisions WHERE review_id=? FOR UPDATE",review);
        var receipt=receipt(initial);workflow.scopedPurchase((String)receipt.get("purchase_id"),MANAGE);requireRequester(initial);
        if(r==null)throw invalid("请重新提交撤回");
        return workflow.maskMoney(workflow.write("purchaseReturnWithdraw:"+id,r.idempotencyKey(),r,MANAGE,OBJECT,id,()->{
            var current=workflow.returnRow(id);
            if(review==null||!review.equals(openReview(current))||reviews.findReview(review).filter(d->"pending_review".equals(d.reviewStatus())).isEmpty())
                throw invalid("没有可以撤回的申请，请刷新后再看");
            boolean whole="pending_approval".equals(current.get("status"));
            reviews.cancelPendingReview(review,auth.currentActor().id(),whole?"退供申请已撤回":"退供作废申请已撤回",true);
            if(whole)jdbc.update("UPDATE purchase_returns SET status='withdrawn' WHERE id=?",id);
            return workflow.returnRow(id);
        },Map.class),(String)receipt.get("project_id"));
    }
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d){
        if(!ACTION.equals(d.actionType())||!OBJECT.equals(d.objectType())||!"approved".equals(d.reviewStatus()))return;
        if(reviews.findReview(d.reviewId()).filter(actual->ACTION.equals(actual.actionType())&&OBJECT.equals(actual.objectType())
                &&Objects.equals(actual.objectId(),d.objectId())&&"approved".equals(actual.reviewStatus())).isEmpty())return;
        var ret=workflow.returnRow(d.objectId());if(!d.reviewId().equals(ret.get("void_review_id")))return;
        workflow.purchaseLock((String)receipt(ret).get("purchase_id"));
        jdbc.update("UPDATE purchase_returns SET status='voided' WHERE id=? AND status='approved' AND void_review_id=?",d.objectId(),d.reviewId());
    }
    private Map<String,Object> receipt(Map<String,Object> ret){return workflow.receipt((String)ret.get("receipt_id"));}
    /** 可撤的那张审批单：退供没批时是退供本身的，批了之后是作废申请的。 */
    private String openReview(Map<String,Object> ret){
        return (String)("pending_approval".equals(ret.get("status"))?ret.get("review_id"):"approved".equals(ret.get("status"))?ret.get("void_review_id"):null);
    }
    private void requireRequester(Map<String,Object> ret){
        var actor=auth.currentActor();
        if(!actor.id().equals(ret.get("requested_by"))&&!auth.isMasterAuthority(actor))
            throw ApiException.forbidden("PURCHASE_RETURN_NOT_REQUESTER","只有申请人本人或最高权限能办");
    }
    private ApiException invalid(String message){return ApiException.conflict("PURCHASE_WORKFLOW_INVALID",message);}
}
