package com.complex.platform.settlement;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.ticketing.TicketingService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * FS-023 到期未核销款：按（售票项目，经营域）归具体域公司、终结状态仍归属且分两类立项、只扣一次实际渠道费、
 * 多人票未到人份在首场次结束时处理。
 *
 * <p>依据：ENUM L48「本条只适用于从未完成检票环节的票或人份……多人票中本人从未刷码的人份……于该场次结束时按本条处理，
 * 不等票面有效期届满……仅扣实际发生的通路费，经第三方渠道售出的再扣实际发生的销售渠道费……各项均只扣一次，余额按原票种
 * 经营域归属……餐饮与零售归城市项目公司」；ENUM L49「两类各自单独立项留痕、不合并」；ENUM L195「选“其他”的商户，必须在
 * 商户档案里指定一家主管公司」；DEC-R8-22「未消耗的剩余入场次数跨场次保留」；PGM L302 尾差单列。
 * FS-024（操作员裁决 2026-10-19 第二轮第 7 条）：「其他」业态归档案指定的主管公司；未指定的该商户单行记错、不卡整批。
 * 夹具时间放在 2012 年，作业只扫到本类自己的行；整类事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class SettlementExpiryAttributionJdbcIntegrationTests {

    private static final Instant T = Instant.parse("2012-03-01T00:00:00Z");
    private static final Instant AFTER = T.plusSeconds(86_400);

    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private TicketingService ticketingService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RouteFeeShares routeFeeShares;
    @Autowired private JdbcSettlementBillRepository bills;

    private final String k = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    /** FS-024：逐商户 try/catch 的「单行记错」落在作业日志，用 ListAppender 收下来断言。 */
    private ListAppender<ILoggingEvent> jobLog;

    @BeforeEach
    void captureJobLog() {
        jobLog = new ListAppender<>();
        jobLog.start();
        ((Logger) LoggerFactory.getLogger(SettlementExpiryJob.class)).addAppender(jobLog);
    }

    @AfterEach
    void detachJobLog() {
        ((Logger) LoggerFactory.getLogger(SettlementExpiryJob.class)).detachAppender(jobLog);
    }

    private String errorLog() {
        return jobLog.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).collect(java.util.stream.Collectors.joining("\n"));
    }

    // ─── 第十八批 DH 段第 395 条 E1-R2 五：定时入口自己开事务（全局执行锁在事务里才拿得住） ──────────────

    /** 生产只走 scheduledExpire，本类自调用 expireUnverified 绕过代理，事务要在这一层开。 */
    @Test
    void scheduledExpireIsTransactional() throws NoSuchMethodException {
        assertThat(org.springframework.core.annotation.AnnotatedElementUtils.hasAnnotation(
                SettlementExpiryJob.class.getMethod("scheduledExpire"), Transactional.class)).isTrue();
    }

    // ─── R1：按（项目，经营域）归具体域公司 ───────────────────────────────────

    @Test
    void expireCateringAndRetailShareGoesToEachProjectsCityCompany() {
        String p1 = project("p1"), p2 = project("p2");
        String c1 = entity("c1", "project_company", p1), c2 = entity("c2", "project_company", p2);
        Tk t1 = ticket("t1", p1, "web", 1, T), t2 = ticket("t2", p2, "web", 1, T);
        String food = ent(t1, "food", 1, "drink", 1, 0, 3000, merchant("food", "catering"));
        String shop = ent(t2, "shop", 1, "drink", 1, 0, 2000, merchant("shop", "retail"));

        expiryJob.expireUnverified(AFTER);

        assertThat(one(food).get("beneficiary_entity_id")).isEqualTo(c1);
        assertThat(one(food).get("project_id")).isEqualTo(p1);
        assertThat(one(shop).get("beneficiary_entity_id")).isEqualTo(c2);
        assertThat(one(shop).get("project_id")).isEqualTo(p2);
    }

    @Test
    void expireBarShareHonorsProjectAttributionOverride() {
        String p = project("bar");
        String other = entity("ovr", "management_company", p);
        jdbc.update("""
                INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind,
                    status, is_draft, updated_by, updated_at)
                VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', FALSE, 'fs023', now())""", "rsa23_" + k, p, other);
        Tk t = ticket("t", p, "web", 1, T);
        String bar = ent(t, "bar", 1, "entry", 1, 0, 5000, merchant("bar", "bar"));

        expiryJob.expireUnverified(AFTER);

        assertThat(one(bar).get("beneficiary_entity_id")).as("项目特例优先于全局默认").isEqualTo(other);
    }

    /** 控制席补充约定（2026-10-19 第二轮）：到期作业逐商户 try/catch，单家失败写该行错误原因、其余照常落账，不再整批抛出。 */
    @Test
    void expireSkipsMerchantWhenCityProjectCompanyMissingOrAmbiguousAndLogsReason() {
        String p = project("none");
        Tk t = ticket("t", p, "web", 1, T);
        String foodMerchant = merchant("food", "catering");
        String food = ent(t, "food", 1, "drink", 1, 0, 3000, foodMerchant);

        assertThatCode(() -> expiryJob.expireUnverified(AFTER)).doesNotThrowAnyException();
        assertThat(rows(food)).isEmpty();
        assertThat(errorLog()).contains(foodMerchant).contains("城市项目公司");

        entity("ca", "project_company", p);
        entity("cb", "project_company", p);
        assertThatCode(() -> expiryJob.expireUnverified(AFTER)).doesNotThrowAnyException();
        assertThat(rows(food)).isEmpty();
    }

    /**
     * FS-024（ENUM L195；操作员裁决 2026-10-19 第二轮第 7 条「到期作业对单家没指定的商户单行记错、不卡整批」）：
     * 「其他」业态商户未在档案指定主管公司 → 该商户的权益不落账、作业日志单行记错（商户与原因），同批其他商户照常落账；
     * 商户自身法律主体（business_entity_id）不是主管公司，不回落。
     */
    @Test
    void expireOtherFormatWithoutSupervisingCompanySkipsThatMerchantAndPostsOthers() {
        String p = project("oth");
        String city = entity("city", "project_company", p);
        String own = entity("own", "management_company", p);
        String other = merchant("oth", "other");
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", own, other);
        Tk t = ticket("t", p, "web", 1, T);
        String e = ent(t, "e", 1, "drink", 1, 0, 1500, other);
        Tk t2 = ticket("t2", p, "web", 1, T);
        String food = ent(t2, "food", 1, "drink", 1, 0, 3000, merchant("food", "catering"));

        assertThatCode(() -> expiryJob.expireUnverified(AFTER)).doesNotThrowAnyException();
        assertThat(rows(e)).as("未指定主管公司的商户不落账、不回落到自身主体").isEmpty();
        assertThat(one(food).get("beneficiary_entity_id")).as("同批其他商户照常落账").isEqualTo(city);
        assertThat(errorLog()).contains(other).contains("主管公司");
    }

    /** FS-024：「其他」业态商户在档案指定了主管公司 → 到期未核销款归该主管公司（裁决「到期归属按该主管公司」）。 */
    @Test
    void expireOtherFormatGoesToDesignatedSupervisingCompany() {
        String p = project("sup");
        String supervisor = entity("sup", "management_company", p);
        String other = merchant("oth", "other");
        jdbc.update("UPDATE merchants SET supervising_company_id = ?, supervising_company_reason = '无对应经营域' WHERE id = ?",
                supervisor, other);
        Tk t = ticket("t", p, "web", 1, T);
        String e = ent(t, "e", 1, "drink", 1, 0, 1500, other);

        assertThatCode(() -> expiryJob.expireUnverified(AFTER)).doesNotThrowAnyException();
        Map<String, Object> row = one(e);
        assertThat(row.get("beneficiary_entity_id")).isEqualTo(supervisor);
        assertThat(num(row, "unverified_amount_cent")).isEqualTo(1500L);
        assertThat(row.get("project_id")).isEqualTo(p);
    }

    // ─── R2：作废终结状态仍须归属；两类分立 ─────────────────────────────────

    @Test
    void forfeitedByTicketExpiryJobStillGetsOneUnverifiedFact() {
        String p = project("ff");
        Tk t = ticket("t", p, "web", 1, T);
        String e = ent(t, "e", 1, "entry", 1, 0, 4000, merchant("bar", "bar"));

        ticketingService.processExpiredPaidEntitlements(AFTER);
        assertThat(jdbc.queryForObject("SELECT status FROM issued_entitlements WHERE id=?", String.class, e))
                .isEqualTo("forfeited");
        expiryJob.expireUnverified(AFTER);

        assertThat(rows(e)).hasSize(1);
        assertThat(one(e).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(num(one(e), "unverified_amount_cent")).isEqualTo(4000L);
    }

    @Test
    void expiryClassifiesNeverCheckedInSeparatelyFromCheckedInLeftover() {
        String p = project("cls");
        String bar = merchant("bar", "bar");
        Tk used = ticket("u", p, "web", 1, T);
        ent(used, "entry", 1, "entry", 1, 1, 6000, bar);
        String drink = ent(used, "drink", 1, "drink", 1, 0, 4000, bar);
        Tk idle = ticket("i", p, "web", 1, T);
        String idleEntry = ent(idle, "entry", 1, "entry", 1, 0, 6000, bar);
        String idleDrink = ent(idle, "drink", 1, "drink", 1, 0, 4000, bar);

        expiryJob.expireUnverified(AFTER);

        assertThat(one(drink).get("unverified_category")).isEqualTo("session_ended");
        assertThat(one(drink).get("transaction_no")).isEqualTo("ST-US-" + drink);
        assertThat(num(one(drink), "unverified_amount_cent")).isEqualTo(4000L);
        assertThat(one(idleEntry).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(one(idleDrink).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(num(one(idleEntry), "unverified_amount_cent") + num(one(idleDrink), "unverified_amount_cent"))
                .isEqualTo(10000L);
    }

    @Test
    void multiUseRemainingTimesCountAsNeverCheckedIn() {
        String p = project("multi");
        String bar = merchant("bar", "bar");
        Tk t = ticket("t", p, "web", 1, T);
        String entry = ent(t, "entry", 1, "entry", 3, 1, 9000, bar);   // 3 次入场用 1 次
        String drink = ent(t, "drink", 1, "drink", 3, 0, 3000, bar);   // 每次一份附带酒水，均未核销

        expiryJob.expireUnverified(AFTER);

        assertThat(rows(entry)).hasSize(1);
        assertThat(one(entry).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(num(one(entry), "unverified_amount_cent")).isEqualTo(6000L);
        Map<String, Long> drinkByCategory = byCategory(drink);
        assertThat(drinkByCategory).containsEntry("never_checked_in", 2000L).containsEntry("session_ended", 1000L);
    }

    // ─── R3：只扣一次实际渠道费并记所用配置 ─────────────────────────────────

    @Test
    void expireDeductsThirdPartyChannelFeeOnceFromUnverifiedShare() {
        String p = project("fee");
        String cfg = channelFee(p, "meituan", 1000, null);
        Tk t = ticket("t", p, "meituan", 1, T);
        String e = ent(t, "e", 1, "entry", 1, 0, 10000, merchant("bar", "bar"));

        expiryJob.expireUnverified(AFTER);
        expiryJob.expireUnverified(AFTER);

        assertThat(rows(e)).hasSize(1);
        Map<String, Object> row = one(e);
        assertThat(num(row, "channel_fee_cent")).isEqualTo(1000L);
        assertThat(row.get("channel_fee_config_id")).isEqualTo(cfg);
        assertThat(num(row, "unverified_amount_cent") - num(row, "channel_fee_cent")).as("归属净额").isEqualTo(9000L);
    }

    /** 第十八批第 3 条（BSM L749「官方渠道售出的票不扣销售渠道费」）：官方渠道不命中任何销售渠道费配置（含通用行）。 */
    @Test
    void officialChannelChargesNoSalesFee() {
        String p = project("off");
        channelFee(p, "meituan", 1000, null);
        channelFee(p, null, 500, null);
        Tk t = ticket("t", p, "web", 1, T);
        String e = ent(t, "e", 1, "entry", 1, 0, 10000, merchant("bar", "bar"));

        expiryJob.expireUnverified(AFTER);

        assertThat(num(one(e), "channel_fee_cent")).as("通用销售渠道费行也不落到官方渠道").isZero();
        assertThat(one(e).get("channel_fee_config_id")).as("官方渠道不用任何销售渠道费配置").isNull();
    }

    /**
     * 第十八批第 3 条（ENUM L48「仅扣实际发生的通路费，经第三方渠道售出的再扣实际发生的销售渠道费……各项均只扣一次」；BSM L749「官方渠道
     * 同样产生」通路费）：官方渠道票未核销 30%，按本单付款时固化的通路费 60 分分摊 round(60×30%)=18，销售渠道费 0。
     */
    @Test
    void expiryDeductsRouteFeeShareOfUnverifiedAmountForOfficialChannel() {
        String p = project("rte");
        Tk t = ticket("t", p, "web", 1, T);
        routeFee(t, 10000, 60);
        String e = ent(t, "e", 1, "entry", 1, 0, 3000, merchant("bar", "bar"));

        expiryJob.expireUnverified(AFTER);

        assertThat(num(one(e), "route_fee_cent")).as("通路费按未核销额占本单实付比例分摊").isEqualTo(18L);
        assertThat(num(one(e), "channel_fee_cent")).isZero();
    }

    @Test
    void fixedFeeChargedOncePerNeverUsedTicketAcrossEntitlements() {
        String p = project("fix");
        String cfg = channelFee(p, "douyin", 0, 100L);
        String bar = merchant("bar", "bar");
        Tk t = ticket("t", p, "douyin", 1, T);
        List<String> ents = List.of(ent(t, "a", 1, "entry", 1, 0, 1000, bar),
                ent(t, "b", 1, "drink", 1, 0, 1000, bar), ent(t, "c", 1, "drink", 1, 0, 1000, bar));

        expiryJob.expireUnverified(AFTER);
        expiryJob.expireUnverified(AFTER);

        long fees = 0, residual = 0;
        for (String e : ents) {
            Map<String, Object> row = one(e);
            assertThat(row.get("channel_fee_config_id")).isEqualTo(cfg);
            fees += num(row, "channel_fee_cent");
            residual += num(row, "channel_fee_residual_cent");
        }
        assertThat(fees).isEqualTo(99L);
        assertThat(residual).as("尾差单列").isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT channel_fee_residual_entity_id FROM settlement_transactions
                 WHERE entitlement_id IN (?, ?, ?) AND channel_fee_residual_cent <> 0""", String.class,
                ents.get(0), ents.get(1), ents.get(2))).isEqualTo("be_ent_platform");
    }

    /**
     * ENUM L48「各项均只扣一次」：单店多人票（无进池核销锚点）未到人份先于首场次结束时整笔扣过固定渠道费，票面到期时到场人份的剩余权益
     * 不再分摊第二次；已落账的未到人份也不再被重扫。
     */
    @Test
    void fixedFeeNotChargedAgainWhenArrivedShareExpiresAfterNoShowShareWasBooked() {
        String p = project("fx2");
        channelFee(p, "douyin", 0, 100L);
        String bar = merchant("bar", "bar");
        Instant validTo = T.plusSeconds(7 * 86_400);
        Tk t = ticket("t", p, "douyin", 2, validTo);
        ent(t, "s1", 1, "entry", 1, 1, 3000, bar);
        String drink = ent(t, "s1d", 1, "drink", 1, 0, 2000, bar);
        String absent = ent(t, "s2", 2, "entry", 1, 0, 5000, bar);
        LocalDate sessionDate = LocalDate.of(2012, 3, 1);
        String venue = "ven23f_" + k, session = "vses23f_" + k;
        jdbc.update("INSERT INTO venue_business_hours (id, venue_id, day_of_week, open_time, close_time, is_draft) VALUES (?, ?, ?, ?, ?, FALSE)",
                "vbh23f_" + k, venue, sessionDate.getDayOfWeek().getValue() % 7, LocalTime.of(20, 0), LocalTime.of(2, 0));
        jdbc.update("INSERT INTO venue_sessions (id, venue_id, session_date, opened_at, status) VALUES (?, ?, ?, ?, 'open')",
                session, venue, sessionDate, Timestamp.from(T));
        jdbc.update("UPDATE ticket_instances SET first_used_at = ?, first_session_key = ? WHERE id = ?",
                Timestamp.from(T), session, t.parent());
        Instant sessionEnd = sessionDate.plusDays(1).atTime(2, 0).atZone(ZoneId.systemDefault()).toInstant();

        expiryJob.expireUnverified(sessionEnd.plusSeconds(3600));
        assertThat(num(one(absent), "channel_fee_cent")).as("未到人份先整笔扣固定费").isEqualTo(100L);

        expiryJob.expireUnverified(validTo.plusSeconds(3600));
        assertThat(num(one(drink), "channel_fee_cent") + num(one(drink), "channel_fee_residual_cent"))
                .as("同票已扣过，到场人份剩余权益不再扣").isZero();
        assertThat(num(one(absent), "channel_fee_cent")).isEqualTo(100L);
    }

    // ─── R4：多人票未到人份在首场次结束时处理 ───────────────────────────────

    @Test
    void multiPersonNoShowSlotSettledAtSessionEndNotAtValidTo() {
        String p = project("mp");
        String bar = merchant("bar", "bar");
        Instant validTo = T.plusSeconds(7 * 86_400);
        Tk t = ticket("t", p, "web", 2, validTo);
        ent(t, "s1", 1, "entry", 1, 1, 5000, bar);
        String absent = ent(t, "s2", 2, "entry", 1, 0, 5000, bar);
        // 首场次：2012-03-01 20:00 开、次日 02:00 闭店（跨夜按实际闭店时刻，不按自然日切）。
        LocalDate sessionDate = LocalDate.of(2012, 3, 1);
        String venue = "ven23_" + k, session = "vses23_" + k;
        jdbc.update("INSERT INTO venue_business_hours (id, venue_id, day_of_week, open_time, close_time, is_draft) VALUES (?, ?, ?, ?, ?, FALSE)",
                "vbh23_" + k, venue, sessionDate.getDayOfWeek().getValue() % 7, LocalTime.of(20, 0), LocalTime.of(2, 0));
        jdbc.update("INSERT INTO venue_sessions (id, venue_id, session_date, opened_at, status) VALUES (?, ?, ?, ?, 'open')",
                session, venue, sessionDate, Timestamp.from(T));
        jdbc.update("UPDATE ticket_instances SET first_used_at = ?, first_session_key = ? WHERE id = ?",
                Timestamp.from(T), session, t.parent());
        Instant sessionEnd = sessionDate.plusDays(1).atTime(2, 0).atZone(ZoneId.systemDefault()).toInstant();

        expiryJob.expireUnverified(sessionEnd.minusSeconds(3600));
        assertThat(rows(absent)).as("场次未结束不处理").isEmpty();

        expiryJob.expireUnverified(sessionEnd.plusSeconds(3600));
        assertThat(rows(absent)).hasSize(1);
        assertThat(one(absent).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(((Timestamp) one(absent).get("business_at")).toInstant()).isEqualTo(sessionEnd);
        assertThat(one(absent).get("beneficiary_entity_id")).isEqualTo("be_ent_platform");

        expiryJob.expireUnverified(validTo.plusSeconds(3600));
        assertThat(rows(absent)).as("票面到期再扫不重复").hasSize(1);
    }

    // ─── 第十八批 AH 段 238-R2／239-R2：场次终结按营业日闭店处理 ──────────────────

    /**
     * 238-R2（BSM:800「一个场次＝一次开门到关门；跨夜场次以该场次的实际闭店时间为准，不按自然日切分」；ENUM:48「同票已开启的那个场次一经结束即永无法入场，
     * 于该场次结束时按本条处理，不等票面有效期届满」）＋239-R2：两人票首场次键是营业日（无场次配置的票），第 2 人未入场、票面到期落在场次中途——
     * 闭店前不处理，闭店后按「从未完成检票环节」处理、业务时刻＝该营业日闭店（出厂次日 07:00、所在地时区）。修复前取票面到期与次日零点较早者，闭店前即处理。
     */
    @Test
    void multiPersonNoShowSlotOfBusinessDayKeyedSessionSettlesAtThatDaysClose() {
        String p = project("ahmp");
        String bar = merchant("bar", "bar");
        LocalDate day = LocalDate.of(2012, 3, 1);
        Instant close = day.plusDays(1).atTime(7, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
        Tk t = ticket("t", p, "web", 2, close.minusSeconds(4 * 3600));
        ent(t, "s1", 1, "entry", 1, 1, 5000, bar);
        String absent = ent(t, "s2", 2, "entry", 1, 0, 5000, bar);
        jdbc.update("UPDATE ticket_instances SET first_used_at = ?, first_session_key = ? WHERE id = ?",
                Timestamp.from(T), day.toString(), t.parent());

        expiryJob.expireUnverified(close.minusSeconds(3600));
        assertThat(rows(absent)).as("票面已到期但场次未结束不处理").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(3600));
        assertThat(one(absent).get("unverified_category")).isEqualTo("never_checked_in");
        assertThat(((Timestamp) one(absent).get("business_at")).toInstant()).isEqualTo(close);
    }

    /**
     * 239-R2（ENUM:46「一经完成检票环节……该票即绑定至当前场次，其全部权益的可用窗口收窄为该场次」；ENUM:48「已完成检票环节（刷码核销成功）、但权益未在该场次内
     * 核销的，按场次终结制作为未核销份额进入分账减除」）：单人票当营业日已入场、票面到期落在场次中途、赠饮未用——闭店前不出到期事实（客人本场仍可核），
     * 闭店后记「场次终结未核销」、业务时刻＝该营业日闭店。修复前票面到期一过即记，闭店前断言即红。
     */
    @Test
    void checkedInTicketsUnusedShareSettlesAtTheSessionCloseNotAtValidTo() {
        String p = project("ahci");
        String bar = merchant("bar", "bar");
        LocalDate day = LocalDate.of(2012, 3, 1);
        Instant close = day.plusDays(1).atTime(7, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
        Tk t = ticket("t", p, "web", 1, close.minusSeconds(4 * 3600));
        String entry = ent(t, "in", 1, "entry", 1, 1, 3000, bar);
        String drink = ent(t, "drink", 1, "drink", 1, 0, 2000, bar);
        entered(entry, p, bar, close.minusSeconds(6 * 3600));

        expiryJob.expireUnverified(close.minusSeconds(3600));
        assertThat(rows(drink)).as("本场未结束不处理").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(3600));
        assertThat(one(drink).get("unverified_category")).isEqualTo("session_ended");
        assertThat(((Timestamp) one(drink).get("business_at")).toInstant()).isEqualTo(close);
    }

    /**
     * 18AH 复核修复（ENUM:46「一经完成检票环节……该票即绑定至当前场次，其全部权益的可用窗口收窄为该场次」；BSM:778「同一场次内不同人可在不同时间分别入场」；
     * BSM:800「场次结束时仍未核销的权益即行终结」）：本场按整张票判，与核销放行 TicketVerificationService.ticketCheckedInThisSession 同口径——两人票第 1 人票面到期前入场、
     * 第 2 人票面到期后才入场（239-R1 放行），第 2 人份未用的赠饮闭店前不出到期事实，闭店后记「场次终结未核销」、业务时刻＝该营业日闭店。
     * 修复前只看本人份自己的入场时刻，闭店前断言即红。
     */
    @Test
    void secondPersonEnteringAfterValidToKeepsItsUnusedShareUntilTheSessionCloses() {
        String p = project("ahc2");
        String bar = merchant("bar", "bar");
        LocalDate day = LocalDate.of(2012, 3, 1);
        Instant close = day.plusDays(1).atTime(7, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
        Instant validTo = close.minusSeconds(4 * 3600);
        Tk t = ticket("t", p, "web", 2, validTo);
        String first = ent(t, "in1", 1, "entry", 1, 1, 3000, bar);
        String second = ent(t, "in2", 2, "entry", 1, 1, 3000, bar);
        String drink = ent(t, "drink2", 2, "drink", 1, 0, 2000, bar);
        entered(first, p, bar, validTo.minusSeconds(1800));
        entered(second, p, bar, validTo.plusSeconds(1800));

        expiryJob.expireUnverified(close.minusSeconds(3600));
        assertThat(rows(drink)).as("本场未结束不处理").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(3600));
        assertThat(one(drink).get("unverified_category")).isEqualTo("session_ended");
        assertThat(((Timestamp) one(drink).get("business_at")).toInstant()).isEqualTo(close);
    }

    /**
     * 第 1138 条 1138-R5（操作员 2026-12-25「场次结束没来的作废、不退」；BSM:807「同票已开启的那个场次一经结束即永无法入场，于该场次结束时按本条处理，不等票面
     * 有效期届满」）：同单按多人票价买的两张单人票，第 1 张入场后第 2 张只有首场次键、没有首次使用时刻——闭店前不处理，闭店后按「从未完成检票环节」结 80.00 元、
     * 业务时刻＝闭店，再跑不重复；只写着自己用过一次又冲正的普通单人票（两列都有）不提前结。修前闭店后仍不处理，断言即红。
     */
    @Test
    void groupPricedNoShowTicketsSettleWhenTheSharedSessionCloses() {
        String p = project("gi1138");
        String bar = merchant("bar", "bar");
        LocalDate day = LocalDate.of(2012, 3, 1);
        Instant close = day.plusDays(1).atTime(7, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
        Tk came = ticket("came", p, "web", 1, close.plusSeconds(20 * 86_400));
        Tk absent = ticket("absent", p, "web", 1, close.plusSeconds(20 * 86_400));
        Tk reversed = ticket("reversed", p, "web", 1, close.plusSeconds(20 * 86_400));
        ent(came, "in", 1, "entry", 1, 1, 8000, bar);
        String noShow = ent(absent, "in", 1, "entry", 1, 0, 8000, bar);
        String again = ent(reversed, "in", 1, "entry", 1, 0, 8000, bar);
        jdbc.update("UPDATE issued_entitlements SET order_id = ? WHERE id = ?", came.order(), noShow);
        jdbc.update("UPDATE ticket_instances SET order_id = ?, seq_in_order = 2 WHERE id = ?", came.order(), absent.parent());
        jdbc.update("UPDATE ticket_instances SET first_session_key = ? WHERE id IN (?, ?, ?)", day.toString(), came.parent(), absent.parent(), reversed.parent());
        jdbc.update("UPDATE ticket_instances SET first_used_at = ? WHERE id IN (?, ?)", Timestamp.from(T), came.parent(), reversed.parent());

        expiryJob.expireUnverified(close.minusSeconds(60));
        assertThat(rows(noShow)).as("场次未结束不处理").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(3600));
        assertThat(one(noShow)).containsEntry("unverified_category", "never_checked_in").containsEntry("unverified_amount_cent", 8000L);
        assertThat(((Timestamp) one(noShow).get("business_at")).toInstant()).isEqualTo(close);
        assertThat(rows(again)).as("普通单人票等票面到期").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(21 * 86_400));
        assertThat(rows(noShow)).hasSize(1);
    }

    /**
     * 1138-R5（ENUM:46「其全部权益的可用窗口收窄为该场次」；BSM:800「场次结束时仍未核销的权益即行终结」）：票面 23:30 到点、同伴已开场，朋友次日 01:00 才入场
     * （1138-R4 放行），他没喝的赠饮 02:30 那次作业不动，闭店后记「场次终结未核销」、业务时刻＝闭店。修前 02:30 就按票面到期结走，断言即红。
     */
    @Test
    void lateFriendUnusedDrinkWaitsForSessionClose() {
        String p = project("gi1138l");
        String bar = merchant("bar", "bar");
        java.time.ZonedDateTime midnight = LocalDate.of(2012, 3, 2).atStartOfDay(com.complex.platform.common.LocalZone.ID);
        Instant close = midnight.plusHours(7).toInstant();
        Tk t = ticket("late", p, "web", 1, midnight.minusMinutes(30).toInstant());
        String entry = ent(t, "in", 1, "entry", 1, 1, 6000, bar);
        String drink = ent(t, "drink", 1, "drink", 1, 0, 2000, bar);
        entered(entry, p, bar, midnight.plusHours(1).toInstant());
        jdbc.update("UPDATE ticket_instances SET first_used_at = ?, first_session_key = '2012-03-01' WHERE id = ?",
                Timestamp.from(midnight.plusHours(1).toInstant()), t.parent());

        expiryJob.expireUnverified(midnight.plusMinutes(150).toInstant());
        assertThat(rows(drink)).as("客人闭店前还能喝").isEmpty();
        expiryJob.expireUnverified(close.plusSeconds(3600));
        assertThat(one(drink)).containsEntry("unverified_category", "session_ended");
        assertThat(((Timestamp) one(drink).get("business_at")).toInstant()).isEqualTo(close);
    }

    // ─── 第 1239 条：入过场的单次票，没用完的份额按首场次结束入账 ─────────────

    /**
     * ENUM:48「已完成检票环节（刷码核销成功）、但权益未在该场次内核销的，按场次终结制作为未核销份额进入分账减除」；BSM:800「场次结束时仍未核销的权益即行终结」：
     * 388.00 元单次通票 7-20 入场、餐饮 50.00 元没吃、票面 8-18 才到期——7-20 营业日过完（7-21 10:00）即记 5000 分、业务时刻＝该营业日闭店（7 月），之后不再记。
     * 改前要等 8-18、记 8 月，断言即红。同样的两次票剩余次数还能再来（BSM:780），照旧等票面到期。
     */
    @Test
    void singleVisitUnusedDiningShareSettlesAtItsSession() {
        String p = project("sv");
        entity("svc", "project_company", p);
        String meal = visitedPass("one", p, 1);
        String again = visitedPass("two", p, 2);

        expiryJob.expireUnverified(DAY_OVER.minusSeconds(3600));
        assertThat(rows(meal)).as("营业日没过完，客人可能还在酒吧里").isEmpty();
        expiryJob.expireUnverified(DAY_OVER);
        expiryJob.expireUnverified(DAY_OVER.plusSeconds(86_400));
        assertThat(one(meal)).containsEntry("unverified_category", "session_ended").containsEntry("unverified_amount_cent", 5000L);
        assertThat(bookedAt(meal)).isEqualTo(CLOSE);
        assertThat(rows(again)).as("两次票").isEmpty();

        expiryJob.expireUnverified(VALID_TO.plusSeconds(86_400));
        assertThat(rows(meal)).hasSize(1);
        assertThat(rows(again)).isNotEmpty().allMatch(row -> VALID_TO.equals(((Timestamp) row.get("business_at")).toInstant()));
    }

    /** 安全事件（BSM:804）等批准时先不落：批准退款后这笔冲不回来。驳回的（1223 NEW1-R1）下一轮照落，退了的不落。 */
    @Test
    void pendingSafetyEventHoldsTheLeftoverShare() {
        String p = project("svs");
        entity("svsc", "project_company", p);
        String kept = visitedPass("kept", p, 1);
        String refunded = visitedPass("back", p, 1);
        for (String meal : List.of(kept, refunded)) {
            jdbc.update("INSERT INTO ticket_safety_events (id, project_id, order_id, parent_ticket_id, slot_index, reason, situation, responsible_entity_id, outcome,"
                    + " status, requested_by, requested_at) SELECT 'tse_' || id, ?, order_id, parent_ticket_id, slot_index, '身体不适', '场内突发情况', 'be_ent_platform',"
                    + " 'refund', 'pending', 'usr_sv', now() FROM issued_entitlements WHERE id = ?", p, meal);
        }
        expiryJob.expireUnverified(DAY_OVER);
        assertThat(rows(kept)).as("等批准").isEmpty();
        assertThat(rows(refunded)).as("等批准").isEmpty();

        jdbc.update("UPDATE ticket_safety_events SET status = 'rejected', closed_by = 'usr_night', closed_at = now(), close_reason = '登记错了客人' WHERE id = ?", "tse_" + kept);
        jdbc.update("UPDATE ticket_safety_events SET status = 'approved' WHERE id = ?", "tse_" + refunded);
        jdbc.update("UPDATE issued_entitlements SET status = 'refunded' WHERE id = ?", refunded);
        expiryJob.expireUnverified(DAY_OVER.plusSeconds(86_400));
        assertThat(bookedAt(kept)).isEqualTo(CLOSE);
        assertThat(rows(refunded)).isEmpty();
    }

    /** 办过故障延期的人份、第三方合作券、补偿补发的权益都不受那一场约束，照旧等票面到期。 */
    @Test
    void extendedShareAndPartnerVoucherWaitForValidTo() {
        String p = project("svx");
        entity("svxc", "project_company", p);
        String extended = visitedPass("ext", p, 1);
        String partner = visitedPass("pv", p, 1);
        String reissued = visitedPass("cmp", p, 1);
        Timestamp day = Timestamp.from(CLOSE.minusSeconds(9 * 3600));
        String fault = "pwf23_" + k;
        jdbc.update("INSERT INTO amusement_park_wide_faults (id, project_id, status, reason, initiated_by, initiated_role, initiated_at, lifted_at)"
                + " VALUES (?, ?, 'lifted', '供电故障', 'seed_sv', 'amusement_head', ?, ?)", fault, p, day, day);
        jdbc.update("INSERT INTO amusement_fault_compensation_batches (id, fault_id, project_id, status, reason, bearer_company_id, validity_days, window_from,"
                + " window_to, event_type) VALUES (?, ?, ?, 'issued', '到场登记', 'be_amusement', 365, ?, ?, 'arrival_registration')", "afcb23_" + k, fault, p, day, day);
        jdbc.update("INSERT INTO amusement_fault_compensation_items (id, batch_id, fault_id, project_id, entitlement_id, parent_ticket_id, slot_index, kind, status,"
                + " created_at) SELECT ?, ?, ?, ?, id, parent_ticket_id, slot_index, 'extend', 'issued', ? FROM issued_entitlements WHERE id = ?",
                "afci23_" + k, "afcb23_" + k, fault, p, day, extended);
        jdbc.update("INSERT INTO partner_voucher_configs (entitlement_template_id, settlement_mode, partner_kind, partner_id)"
                + " SELECT entitlement_template_id, 'free_marketing', 'merchant', merchant_id FROM issued_entitlements WHERE id = ?", partner);
        jdbc.update("UPDATE issued_entitlements SET compensation_item_id = ? WHERE id = ?", "afci23_" + k, reissued);

        expiryJob.expireUnverified(DAY_OVER.plusSeconds(86_400));
        assertThat(List.of(rows(extended), rows(partner), rows(reissued))).allMatch(List::isEmpty);
        expiryJob.expireUnverified(VALID_TO.plusSeconds(86_400));
        assertThat(List.of(bookedAt(extended), bookedAt(partner), bookedAt(reissued))).containsOnly(VALID_TO);
    }

    /**
     * BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」：当晚吃过、过了那个营业日才冲正的餐饮，7 月平台单还没结付就记 7 月；结付了就记作业那个月，
     * 7 月的合计不再变。改前一律记 7 月，那 50.00 元没有哪张单会付，断言即红。
     */
    @Test
    void shareFreedAfterTheVisitMonthIsPaidOutLandsInTheRunMonth() {
        String p = project("late");
        entity("latec", "project_company", p);
        String before = visitedPass("before", p, 1);
        String after = visitedPass("after", p, 1);
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id IN (?, ?)", before, after);
        expiryJob.expireUnverified(DAY_OVER);
        assertThat(rows(before)).as("都吃过了").isEmpty();

        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE id = ?", before);
        expiryJob.expireUnverified(DAY_OVER.plusSeconds(86_400));
        assertThat(bookedAt(before)).as("7 月还没结付").isEqualTo(CLOSE);

        paidOutJuly();
        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE id = ?", after);
        expiryJob.expireUnverified(AUGUST_RUN);
        assertThat(bookedAt(after)).as("7 月已结付").isEqualTo(AUGUST_RUN);
        assertThat(List.of(catering(p, 7), catering(p, 8))).as("7 月不变，8 月付").containsExactly(5000L, 5000L);
    }

    /**
     * 第 1240 条：份额入过账以后用掉的份数又变了，下一轮只补差额，原来那笔不改，客人用掉的与没用的合起来始终是 50.00 元。甲：两份吃了一份、25.00 元已入账，吃过的那份事后冲正，
     * 再补 25.00 元（改前没人记）；乙：一份没吃、50.00 元已入账，误刷冲正后换天来吃掉，冲回 50.00 元（改前两边各记一遍）；丙：冲正后一直没来，还是那 50.00 元。
     * 第三方渠道费 10%、通路费 0.60 元按同样的比例一起补、一起冲。
     */
    @Test
    void bookedShareFollowsWhatWasFinallyUsed() {
        String p = project("fix");
        entity("fixc", "project_company", p);
        channelFee(p, "meituan", 1000, null);
        String half = visitedPass("half", p, 1, "meituan");
        String back = visitedPass("back", p, 1, "meituan");
        String gone = visitedPass("gone", p, 1, "meituan");
        jdbc.update("UPDATE issued_entitlements SET total_times = 2, used_times = 1 WHERE id = ?", half);
        for (String tag : List.of("half", "back", "gone")) {
            routeFee(new Tk(tag + "_" + k, "o23_" + tag + "_" + k, null, null, null, VALID_TO), 10_000, 60);
        }
        expiryJob.expireUnverified(DAY_OVER);
        assertThat(List.of(booked(half), booked(back), booked(gone))).containsExactly("2500|250|15", "5000|500|30", "5000|500|30");

        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE id = ?", half);
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", back);
        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE parent_ticket_id = (SELECT parent_ticket_id FROM issued_entitlements WHERE id = ?)", gone);
        jdbc.update("UPDATE ticket_instances SET first_session_key = NULL WHERE id = (SELECT parent_ticket_id FROM issued_entitlements WHERE id = ?)", gone);
        for (Instant run : List.of(DAY_OVER.plusSeconds(86_400), DAY_OVER.plusSeconds(2 * 86_400), VALID_TO.plusSeconds(86_400))) {
            expiryJob.expireUnverified(run);
        }
        assertThat(List.of(booked(half), booked(back), booked(gone))).containsExactly("5000|500|30", "0|0|0", "5000|500|30");
        assertThat(List.of(rows(half).size(), rows(back).size(), rows(gone).size())).as("差额只补一次").containsExactly(2, 2, 1);
        assertThat(rows(back)).as("7 月还没结付，冲回也记 7 月").allMatch(row -> CLOSE.equals(((Timestamp) row.get("business_at")).toInstant()));

        paidOutJuly();
        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE id = ?", back);
        expiryJob.expireUnverified(AUGUST_RUN);
        assertThat(booked(back)).as("又冲正了").isEqualTo("5000|500|30");
        assertThat(rows(back)).as("7 月已结付，记作业那个月").anyMatch(row -> AUGUST_RUN.equals(((Timestamp) row.get("business_at")).toInstant()));
    }

    /**
     * 第 1240 条：已固化进池的酒吧份额，入过场的由月结在池里处理，这里票面到期前什么都不记。误刷冲正后客人一直没来，票面到期按「从未完成检票环节」记 40.00 元；
     * 改前入场次日先落一条 0 元的，冲正后这 40.00 元再没人记，断言即红。没冲正的到期只留 0 元一条，再跑也不补：那 40.00 元池里已经处理过。
     */
    @Test
    void pooledBarShareIsStillBookedWhenTheMistakenScanIsReversed() {
        String p = project("pool");
        entity("poolc", "project_company", p);
        String drink = pooledDrink("pool", p);
        String stayed = pooledDrink("stay", p);
        String parent = jdbc.queryForObject("SELECT parent_ticket_id FROM issued_entitlements WHERE id = ?", String.class, drink);

        expiryJob.expireUnverified(DAY_OVER);
        assertThat(rows(drink)).as("票面到期前不记").isEmpty();
        jdbc.update("UPDATE issued_entitlements SET used_times = 0 WHERE parent_ticket_id = ?", parent);
        jdbc.update("UPDATE ticket_instances SET first_session_key = NULL WHERE id = ?", parent);
        expiryJob.expireUnverified(VALID_TO.plusSeconds(86_400));
        expiryJob.expireUnverified(VALID_TO.plusSeconds(2 * 86_400));
        assertThat(one(drink)).containsEntry("unverified_category", "never_checked_in").containsEntry("unverified_amount_cent", 4000L);
        assertThat(one(stayed)).containsEntry("unverified_category", "session_ended").containsEntry("unverified_amount_cent", 0L);
    }

    /** 同样入过场的单次通票，另有一杯已固化进池的酒水 40.00 元没喝。 */
    private String pooledDrink(String tag, String project) {
        String parent = jdbc.queryForObject("SELECT parent_ticket_id FROM issued_entitlements WHERE id = ?", String.class, visitedPass(tag, project, 1));
        String key = tag + "_" + k;
        String bar = merchant("bar", "bar");
        com.complex.platform.support.PassPoolFixtures.snapshot(jdbc, parent, project, 4000, bar);
        return ent(new Tk(key, "o23_" + key, parent, "tt23_" + key, "et23_" + key, VALID_TO), "drink", 1, "drink", 1, 0, 4000, bar);
    }

    /** 8-05 02:30 那次作业。 */
    private static final Instant AUGUST_RUN = LocalDate.of(2012, 8, 5).atTime(2, 30).atZone(com.complex.platform.common.LocalZone.ID).toInstant();

    /** 7 月平台单已结付。 */
    private void paidOutJuly() {
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, NULL, DATE '2012-07-01', DATE '2012-07-31', 'settled')",
                "sb23_" + k);
    }

    /** 月结按业态汇总的 2012 年某月到期未核销净额，餐饮那行。 */
    private long catering(String project, int month) {
        LocalDate first = LocalDate.of(2012, month, 1);
        return bills.aggregateUnverifiedNetByFormat(project, first.atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant(),
                first.plusMonths(1).atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant()).getOrDefault("catering", 0L);
    }

    /** 这份权益已入账的未核销额、销售渠道费、通路费合计。 */
    private String booked(String ent) {
        return jdbc.queryForObject("SELECT SUM(unverified_amount_cent) || '|' || SUM(channel_fee_cent) || '|' || SUM(route_fee_cent) FROM settlement_transactions"
                + " WHERE entitlement_id = ? AND transaction_type = 'unverified_expired'", String.class, ent);
    }

    private static final LocalDate VISIT = LocalDate.of(2012, 7, 20);
    /** 出厂营业日：次日 07:00 闭店、10:00 换日。 */
    private static final Instant CLOSE = VISIT.plusDays(1).atTime(7, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
    private static final Instant DAY_OVER = CLOSE.plusSeconds(3 * 3600);
    private static final Instant VALID_TO = LocalDate.of(2012, 8, 18).atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant();

    /** 388.00 元单人通票：7-20 用过一次入场（共 visits 次），餐饮份额 50.00 元没用；返回餐饮那条。 */
    private String visitedPass(String tag, String project, int visits) {
        return visitedPass(tag, project, visits, "web");
    }

    private String visitedPass(String tag, String project, int visits, String channel) {
        Tk t = ticket(tag, project, channel, 1, VALID_TO);
        String entry = ent(t, "in", 1, "entry", visits, 1, 33_800, merchant("bar", "bar"));
        entered(entry, project, merchant("bar", "bar"), CLOSE.minusSeconds(9 * 3600));
        jdbc.update("UPDATE ticket_instances SET first_used_at = ?, first_session_key = ? WHERE id = ?", Timestamp.from(CLOSE.minusSeconds(9 * 3600)),
                VISIT.toString(), t.parent());
        return ent(t, "meal", 1, "dining", visits, 0, 5000, merchant("meal", "catering"));
    }

    private Instant bookedAt(String ent) {
        return ((Timestamp) one(ent).get("business_at")).toInstant();
    }

    // ─── 夹具 ────────────────────────────────────────────────────────────────

    private record Tk(String tag, String order, String parent, String type, String template, Instant validTo) {
    }

    private String project(String tag) {
        String id = "p23_" + tag + "_" + k;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, id);
        return id;
    }

    private String entity(String tag, String role, String project) {
        String id = "be23_" + tag + "_" + k;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, id, role);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", id, project);
        return id;
    }

    private String merchant(String tag, String format) {
        String id = "m23_" + tag + "_" + k;
        jdbc.update("""
                INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)
                VALUES (?, ?, ?, 'active', now(), now()) ON CONFLICT (id) DO NOTHING""", id, id, format);
        return id;
    }

    private String channelFee(String project, String channel, int bps, Long fixed) {
        String id = "cfc23_" + channel + "_" + k;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, fixed_amount_cent, status, is_draft) VALUES (?, ?, ?, ?, ?, 'active', FALSE)",
                id, project, channel, bps, fixed);
        return id;
    }

    /** 本单一笔已固化通路费的付款（付款成功时按支付通路固化，见 RouteFeeShares）。 */
    private void routeFee(Tk t, long amountCent, long feeCent) {
        String pay = "pi23_" + t.tag();
        jdbc.update("""
                INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status,
                    created_at, updated_at) VALUES (?, 'ticket_order', ?, ?, 'CNY', 'wechat', 'succeeded', now(), now())""",
                pay, t.order(), amountCent);
        jdbc.update("""
                INSERT INTO ticket_payment_route_fees (payment_intent_id, order_id, payment_channel, amount_cent, fee_bps, fee_cent)
                VALUES (?, ?, 'wechat', ?, 60, ?)""", pay, t.order(), amountCent, feeCent);
    }

    private Tk ticket(String tag, String project, String channel, int people, Instant validTo) {
        String key = tag + "_" + k;
        Tk t = new Tk(key, "o23_" + key, "ti23_" + key, "tt23_" + key, "et23_" + key, validTo);
        Timestamp at = Timestamp.from(T.minusSeconds(86_400));
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at) VALUES (?, 'FS023', 'fixed', FALSE, 'active', ?, ?)",
                t.type(), at, at);
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at, updated_at)
                VALUES (?, 'FS023', 'entry', 1, 0, 'active', ?, ?)""", t.template(), at, at);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id)
                VALUES (?, ?, ?, 1, ?, 0, 'CNY', 'paid', 'issued', 'created', ?, ?, ?)""",
                t.order(), t.order(), t.type(), channel, at, at, project);
        // 第十八批第 3 条：付款成功时按订单项目与销售渠道固化销售渠道费所用配置（同真实付款链）。
        routeFeeShares.fixSalesChannelFee(t.order());
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status,
                    created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, 1, 'active', ?, ?)""", t.parent(), t.parent(), t.order(), t.type(), people, at, at);
        return t;
    }

    private String ent(Tk t, String name, int slot, String type, int total, int used, long allocated, String merchant) {
        String id = "e23_" + name + "_" + t.tag();
        Timestamp at = Timestamp.from(T.minusSeconds(86_400));
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,
                    merchant_id, venue_id, point_id, total_times, used_times, value_amount_cent, status, valid_from, valid_to,
                    created_at, updated_at, num_people, allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?, 0, 'active', ?, ?, ?, ?, 1, ?, ?, ?)""",
                id, t.type(), t.order(), t.template(), "c_" + id, type, merchant, total, used, at,
                Timestamp.from(t.validTo()), at, at, allocated, t.parent(), slot);
        return id;
    }

    /** 第十八批 AH 段 239-R2：该人份一笔入场核销结算行（到期作业按它定入场营业日）。 */
    private void entered(String ent, String project, String merchant, Instant at) {
        Timestamp ts = Timestamp.from(at);
        jdbc.update("""
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, verification_id, entitlement_type,
                    verified_count, total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent,
                    beneficiary_type, merchant_id, project_id, settlement_status, entitlement_valid_to, created_at, updated_at, business_at)
                VALUES (?, ?, 'verification_settled', ?, ?, 'entry', 1, 1, 1, 3000, 3000, 0, 'merchant', ?, ?, 'draft', ?, ?, ?, ?)""",
                "st_vs_" + ent, "ST-VS-" + ent, ent, "ver_" + ent, merchant, project, ts, ts, ts, ts);
    }

    private List<Map<String, Object>> rows(String ent) {
        return jdbc.queryForList("SELECT * FROM settlement_transactions WHERE entitlement_id = ? AND transaction_type = 'unverified_expired' ORDER BY transaction_no", ent);
    }

    private Map<String, Object> one(String ent) {
        List<Map<String, Object>> rows = rows(ent);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private Map<String, Long> byCategory(String ent) {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        for (Map<String, Object> row : rows(ent)) {
            out.put(String.valueOf(row.get("unverified_category")), num(row, "unverified_amount_cent"));
        }
        return out;
    }

    private static long num(Map<String, Object> row, String col) {
        return ((Number) row.get(col)).longValue();
    }
}
