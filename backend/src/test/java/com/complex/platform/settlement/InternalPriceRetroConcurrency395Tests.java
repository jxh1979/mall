package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static com.complex.platform.settlement.InternalPriceRetroFixture.master;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.voucher.VoucherRepository;
import com.complex.platform.voucher.VoucherSettlementPrice;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1P-R4 ⑪（E1P-R4 二「先锁后读，两句分开」，与券核销「先锁券行」串行）：两线程，不开测试事务。
 * 两边都要看见的综合体、店、价目两版（8000 停用、9000 今天起）与一张发在范围里、还没核销的积分券先提交，测完自己清。
 * 核销先持锁那例：执行一方的日结标记、付账日规则与申请都在它自己的事务里，走结算配置页「执行」真实请求，取完结果即回滚。
 * 执行先持锁那例：执行结果要提交给核销读，只直调取数（真锁）与执行写明细、改执行状态两步（付账日与日历是全库共用的行，不提交），清掉申请与明细。
 * 去掉 FOR UPDATE 或锁与取数合成一句红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class InternalPriceRetroConcurrency395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private VoucherRepository vouchers;
    @Autowired private VoucherSettlementPrice voucherPrices;
    @Autowired private InternalPriceRetroRecalculator recalculator;
    @Autowired private JdbcSettlementConfigRetroRepository retroRepository;

    private final String k = Long.toHexString(System.nanoTime());
    private final String project = "prj_iprc_" + k;
    private final String shop = "m_iprc_" + k;
    private final String code = "k_iprc_" + k;
    private final String definition = "vd_iprc_" + k;
    private final String instance = "vi_iprc_" + k;
    private final String app = "scra_iprc_" + k;
    private final String payable = "arap_iprc_" + k;
    private final Instant activated = Instant.now().minusSeconds(3600);
    private final String version = "ipc_iprc_new_" + k;
    private LocalDate today;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '并发内部价追溯综合体', 'active',"
                + " now() - interval '400 days', now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '并发面馆', 'catering', 'active', ?, now() - interval '400 days', now())", shop, project);
        today = businessDays.merchantBusinessDate(project, shop, Instant.now());
        String old = "ipc_iprc_old_" + k;
        catalog(old, 8000, "inactive", today.minusDays(60), today.minusDays(60).atStartOfDay(LocalZone.ID).toInstant());
        catalog(version, 9000, "active", today, activated);
        jdbc.update("""
                INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent, internal_price_cent,
                    catalog_item_code, status) VALUES (?, '并发套餐券', 'merchant_discount', 'in_store_staff', 'internal_price', ?, 8000, 8000, ?, 'active')""",
                definition, shop, code);
        jdbc.update("""
                INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, status, issued_at, expires_at, settlement_price_cent,
                    settlement_catalog_entry_id, settlement_issue_date)
                VALUES (?, ?, 'cus_iprc', ?, 'points_redemption', 'issued', ?, now() + interval '30 days', 8000, ?, ?)""", instance, definition, "QC" + k,
                Timestamp.from(at(today.minusDays(3), 12)), old, Date.valueOf(today.minusDays(3)));
    }

    @AfterEach
    void clean() {
        SecurityContextHolder.clearContext();
        AppendOnlyTestBypass.updateOnTable(jdbc, "voucher_redemption_records", "trg_append_only_ud",
                "DELETE FROM voucher_redemption_records WHERE voucher_instance_id = ?", instance);
        AppendOnlyTestBypass.updateOnTable(jdbc, "ar_ap_items", "trg_append_only_d", "DELETE FROM ar_ap_items WHERE id = ?", payable);
        jdbc.update("DELETE FROM settlement_config_retro_items WHERE application_id = ?", app);
        jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id = ?", app);
        jdbc.update("DELETE FROM voucher_instances WHERE id = ?", instance);
        jdbc.update("DELETE FROM voucher_definitions WHERE id = ?", definition);
        jdbc.update("DELETE FROM internal_price_catalog WHERE item_code = ?", code);
        jdbc.update("DELETE FROM merchants WHERE id = ?", shop);
        jdbc.update("DELETE FROM projects WHERE id = ?", project);
    }

    /** 核销事务持券行锁未提交时执行追溯：执行等锁（500 毫秒内不返回），核销提交后按已核销取数、补挂 1000，不落「没核销」。 */
    @Test
    void executionWaitsForRedemption() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> redemption = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                vouchers.lockInstance(instance);
                redeemAt(8000);
                locked.countDown();
                hold(release);
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> execution = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                tx.setRollbackOnly();
                return executeThroughEndpoint();
            }));
            assertThatThrownBy(() -> execution.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            redemption.get(10, TimeUnit.SECONDS);
            assertThat(execution.get(60, TimeUnit.SECONDS)).isEqualTo("payable|partner_voucher|1000|" + shop + "|已挂账");
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    /** 执行先持券行锁（取数前先锁）：核销（先锁券行再取价）等到执行提交，按追溯后的 9000 付。 */
    @Test
    void redemptionWaitsForExecution() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<String> execution = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                SettlementConfigRetroRecalculator.RetroScope scope = new SettlementConfigRetroRecalculator.RetroScope(app, recalculator.version(version),
                        today.minusDays(10), today.minusDays(1), activated, Set.of(project));
                List<SettlementConfigRetroRecalculator.RetroDocument> docs = recalculator.documents(scope);
                application();
                retroRepository.upsertExecutedItems(app, docs, Map.of());
                retroRepository.markExecuted(app, docs.stream().mapToLong(SettlementConfigRetroRecalculator.RetroDocument::impactCent).sum(),
                        docs.size(), 0, Instant.now());
                locked.countDown();
                hold(release);
                return docs.size() + docs.stream().map(d -> "|" + d.documentId() + "|" + d.impactCent()).reduce("", String::concat);
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Long> redemption = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                tx.setRollbackOnly();
                vouchers.lockInstance(instance);
                return voucherPrices.price(instance);
            }));
            assertThatThrownBy(() -> redemption.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(execution.get(10, TimeUnit.SECONDS)).isEqualTo("1|" + instance + "|1000");
            assertThat(redemption.get(10, TimeUnit.SECONDS)).isEqualTo(9000L);
        } finally {
            release.countDown();
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    /** 执行一方：日结标记、付账日规则与申请（最高权限本人提交、待执行）都在本线程事务里，走结算配置页「执行」真实请求。返回「台账|这张券的明细」。 */
    private String executeThroughEndpoint() {
        markRangeFinal(jdbc, "project", project, today.minusDays(11), today);
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by,
                    decided_at) VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                    'fixture-approver', now() + interval '1 day')""", "ipdr_iprc_" + k);
        application();
        try {
            mockMvc.perform(post(InternalPriceRetroFixture.BASE + "/retro-applications/" + app + "/execute").with(master())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\": \"iprc-" + k + "\"}")).andExpect(status().isOk());
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        String ledger = String.join(",", jdbc.queryForList("""
                SELECT i.direction || '|' || i.source_type || '|' || i.amount_cent || '|' || i.counterparty_id FROM ar_ap_items i
                  JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id WHERE l.application_id = ? AND l.entry = 'adjust'""", String.class, app));
        List<Boolean> posted = jdbc.queryForList("SELECT adjustment_ref IS NOT NULL FROM settlement_config_retro_items WHERE application_id = ?"
                + " AND phase = 'executed' AND document_id = ?", Boolean.class, app, instance);
        return ledger + (posted.isEmpty() ? "|不在列" : posted.getFirst() ? "|已挂账" : "|没核销");
    }

    /** 最高权限本人提交、待执行的申请（范围：发券前 10 天到昨天，单据早于 9000 那版启用时刻）。 */
    private void application() {
        jdbc.update("""
                INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, retro_before, project_ids,
                    reason_category, reason, status, fee_label, submitted_by)
                VALUES (?, 'internal_price_item', ?, ?, ?, ?, ARRAY[?]::text[], 'late_contract', '并发', 'pending_execute', '内部结算价', ?)""",
                app, version, Date.valueOf(today.minusDays(10)), Date.valueOf(today.minusDays(1)), Timestamp.from(activated), project,
                SessionIssuer.MASTER_USER_ID);
    }

    /** 核销一方锁券行之后的写入（与 VoucherService 核销同序：改状态、挂原应付、写核销记录）。 */
    private void redeemAt(long price) {
        jdbc.update("UPDATE voucher_instances SET status = 'redeemed', redeemed_at = now() WHERE id = ?", instance);
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,
                    currency, due_date, accounting_period, status, created_at, updated_at, project_id)
                VALUES (?, ?, 'payable', ?, 'partner_voucher', ?, ?, 0, ?, 'CNY', current_date, to_char(current_date, 'YYYY-MM'), 'pending_payment',
                    now(), now(), ?)""", payable, payable, shop, "vrr_iprc_" + k, price, price, project);
        jdbc.update("""
                INSERT INTO voucher_redemption_records (id, voucher_instance_id, definition_id, voucher_kind, customer_id, merchant_id, redeem_method,
                    settlement_mode, settlement_amount_cent, ar_ap_item_id, redeemed_at, business_date)
                VALUES (?, ?, ?, 'merchant_discount', 'cus_iprc', ?, 'in_store_staff', 'internal_price', ?, ?, now(), ?)""",
                "vrr_iprc_" + k, instance, definition, shop, price, payable, Date.valueOf(today));
    }

    private void catalog(String id, long price, String state, LocalDate effectiveFrom, Instant activatedAt) {
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, effective_from,
                    activated_at, pack_quantity, created_at, updated_at)
                VALUES (?, ?, ?, 'food', '套餐券', ?, ?, FALSE, ?, ?, 1, now() - interval '400 days', now())""", id, code, shop, price, state,
                Date.valueOf(effectiveFrom), Timestamp.from(activatedAt));
    }

    private static void hold(CountDownLatch release) {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
