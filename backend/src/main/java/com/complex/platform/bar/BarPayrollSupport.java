package com.complex.platform.bar;

// 文件版本：V0.04

import static com.complex.platform.common.Strings.requireText;
import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.PlatformRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Bar 原件共用的范围和持久化校验；不对外提供任意员工收入读取。 */
@Component
class BarPayrollSupport {
    static final String VIEW="bar.payroll.view", MANAGE="bar.payroll.manage";
    final JdbcTemplate jdbc;
    final AuthorizationService auth;
    final JdbcStaffRepository staff;
    final AccessRepository access;
    final PlatformRepository platform;
    final ObjectMapper json;
    BarPayrollSupport(JdbcTemplate jdbc,AuthorizationService auth,JdbcStaffRepository staff,
            AccessRepository access,PlatformRepository platform,ObjectMapper json) {
        this.jdbc=jdbc;this.auth=auth;this.staff=staff;this.access=access;this.platform=platform;this.json=json;
    }
    record Scope(String project,String merchant) {}
    Scope tableScope(String tableId) {
        return jdbc.query("SELECT s.project_id,t.merchant_id FROM bar_tables t JOIN spaces s ON s.id=t.space_id WHERE t.id=?",
            (rs,n)->new Scope(rs.getString(1),rs.getString(2)),tableId).stream().findFirst()
            .filter(s->s.project()!=null && s.merchant()!=null)
            .orElseThrow(()->conflict("BAR_PAYROLL_SCOPE_REQUIRED","台位须关联真实综合体铺位及商户后才能登记服务收入"));
    }
    void requireScope(String project,String merchant,String permission) {
        auth.requirePermission(permission);
        var actor=auth.currentActor();
        if(!auth.canReachProject(actor,project,permission)
                || (actor.merchantId()!=null && !Objects.equals(actor.merchantId(),merchant)))
            throw ApiException.forbidden("BAR_PAYROLL_SCOPE_MISMATCH","无权处理该综合体和商户的服务收入");
    }
    /** 第十八批 AY 段第 344 条 344-R1（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：读取入口的范围闸——最高权限只核权限码、看全部综合体与酒吧；其余账号同 {@link #requireScope}。写入口仍调 requireScope。 */
    void requireReadScope(String project,String merchant,String permission) {
        if(auth.isMasterAuthority(auth.currentActor())) {auth.requirePermission(permission);return;}
        requireScope(project,merchant,permission);
    }
    boolean inScope(String project,String merchant,String permission) {
        var actor=auth.currentActor();
        return auth.isMasterAuthority(actor) || auth.canReachProject(actor,project,permission)
            && (actor.merchantId()==null || Objects.equals(actor.merchantId(),merchant));
    }
    String operationCompany(String project,String merchant) {
        var m=platform.findMerchantById(requireText(merchant,"merchant_id"))
            .orElseThrow(()->invalid("商户不存在"));
        if(!Objects.equals(project,m.projectId()))throw invalid("商户须先确认所属综合体");
        String company=platform.findActiveBusinessEntityBindingByMerchantId(merchant)
            .map(b->b.operationEntityId()).orElse(m.businessEntityId());
        // 775-R3：公司暂停、拉黑后名下在营的店照常营业，这里不核公司在用，只核与综合体有关联。
        if(company==null || jdbc.queryForObject("SELECT count(*) FROM business_entity_projects WHERE business_entity_id=? AND project_id=?",
                Integer.class,company,project)!=1)throw invalid("经营公司须具有该综合体的经营主体关联");
        return company;
    }
    String settlementCompany(String merchant) {
        var m=platform.findMerchantById(merchant).orElseThrow(()->invalid("商户不存在"));
        return requireText(platform.findActiveBusinessEntityBindingByMerchantId(merchant)
            .map(b->b.settlementEntityId()).orElse(m.settlementEntityId()),"settlement_entity_id");
    }
    void requireCompanyProject(String company,String project) {
        if(company==null || jdbc.queryForObject("SELECT count(*) FROM business_entity_projects p JOIN business_entities e ON e.id=p.business_entity_id WHERE p.business_entity_id=? AND p.project_id=? AND e.status='active'",
                Integer.class,company,project)!=1)throw invalid("经营公司须具有该综合体的有效经营主体关联");
    }
    /** 第十八批 AB 段第 191 条 191-R4（BSM:1143「其他公司的人员派驻到某家酒吧工作期间，由该酒吧负责排班、现场考勤和履约调度」；
     *  BSM:1077「主责服务提供人按当日该场次排班指派到该卡座」）：本人以 bar.order.create 触及该项目，或本人持该码且此刻所属该酒吧营业日（第十八批裁决 46）
     *  派驻到该商户（只看起止日期）；其余条件不变，付款主体仍取档案所属主体。 */
    String requireWorker(String user,String project,String merchant) {
        var p=staff.findProfileByUserId(requireText(user,"user_id")).orElseThrow(()->invalid("服务人员须有员工档案"));
        var u=access.findUserById(user).orElseThrow(()->invalid("服务人员账号不存在"));
        var subject=new AccessActor(u.id(),u.username(),u.accountType(),u.organizationId(),u.merchantId(),u.status());
        if(!"active".equals(u.status()) || !"active".equals(p.status()) || !"approved".equals(p.registrationStatus())
                || p.archivedAt()!=null || !List.of("employed","trial").contains(p.employmentStatus())
                || access.isEmploymentBusinessBlocked(user,Instant.now())
                || !(auth.canReachProject(subject,project,"bar.order.create")
                    || (merchant!=null && auth.canReachProject(subject,u.organizationId(),"bar.order.create")
                        && staff.dispatchAt(user,merchant,Instant.now()).isPresent()))
                || (p.merchantId()!=null && !Objects.equals(p.merchantId(),merchant))
                || (u.merchantId()!=null && !Objects.equals(u.merchantId(),merchant)))
            throw conflict("BAR_SERVICE_WORKER_INVALID","服务人员须在岗且具有本综合体及商户的点单工作权限");
        return requireText(p.companyId(),"payer_company_id");
    }
    String encode(Object value) {try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    <T>T decode(String text,Class<T> type) {try{return json.readValue(text,type);}catch(Exception e){throw new IllegalStateException(e);}}
    List<String> strings(String text) {try{return json.readValue(text,new TypeReference<List<String>>(){});}catch(Exception e){throw new IllegalStateException(e);}}
    void lock(String key) {jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},"bar-payroll:"+key);}
    static String id(String prefix) {return prefix+"_"+UUID.randomUUID().toString().replace("-","");}
    static String eventKey(String value) {return "bar_event_"+UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    static Timestamp ts(Instant value) {return value==null?null:Timestamp.from(value);}
    static YearMonth month(String value) {try{if(value==null || !value.matches("\\d{4}-\\d{2}"))throw new IllegalArgumentException();return YearMonth.parse(value);}catch(RuntimeException e){throw invalid("月份须为 YYYY-MM");}}
    static ApiException invalid(String message) {return ApiException.badRequest("BAR_PAYROLL_INVALID",message);}
    static ApiException conflict(String code,String message) {return ApiException.conflict(code,message);}
}
