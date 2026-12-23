package com.complex.platform.analytics;
// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.complex.platform.bar.BarRevenueSourceService;
import com.complex.platform.bar.BarRevenueSourceService.*;
import com.complex.platform.common.BusinessDayResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.test.util.ReflectionTestUtils;

class BarRevenueConsumerTests {
    private final LocalDate day=LocalDate.of(2026,9,4);
    private final BusinessDayResolver days=new BusinessDayResolver();
    private final Instant from=days.start(null, null, day),to=days.end(null, null, day);
    private final BarRevenueSourceService sources=mock(BarRevenueSourceService.class);
    private final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
    private final JdbcAnalyticsRepository repository=new JdbcAnalyticsRepository(jdbc,new ObjectMapper(),days);

    @Test void detailAndEtlUseConfirmedGoodsAndWithheldWithoutCountingCustodialCash() {
        ReflectionTestUtils.setField(repository,"barRevenueSources",sources);
        when(jdbc.queryForList(anyString(),any(SqlParameterSource.class),eq(String.class))).thenReturn(List.of("merchant"));
        when(sources.completedCollections("merchant",from,to)).thenReturn(List.of(
            new CollectionRevenue("bill","merchant","project",from,10000,8000L,1000,1000,"confirmed",List.of()),
            new CollectionRevenue("partial","merchant","project",from,3000,null,0,0,"payment_pending",List.of("整单未付清"))));
        when(sources.withheldServiceFees("merchant",day,day.plusDays(1))).thenReturn(List.of(
            new WithheldRevenue("bill","merchant","project",day,"run",300L,"confirmed",List.of()),
            new WithheldRevenue("unclosed","merchant","project",day,null,null,"pending",List.of("待月结"))));
        var detail=repository.barSettlementRevenueDetail(from,to,10,0);
        assertThat(detail.summaryValue()).isEqualByComparingTo("8300");
        assertThat(detail.totalRows()).isEqualTo(4);
        assertThat(detail.rows().stream().filter(row->row.get("settlementAmountCent")==null)).hasSize(2);
        assertThat(detail.rows().getFirst()).containsEntry("collectedAmountCent",10000L)
            .containsEntry("serviceFeeCent",1000L).containsEntry("tipCent",1000L);
        var secondPage=repository.barSettlementRevenueDetail(from,to,2,2);
        assertThat(secondPage.rows()).hasSize(2);
        assertThat(secondPage.summaryValue()).isEqualByComparingTo(detail.summaryValue());
        assertThat(repository.sumBarRevenueCentsByMerchant(day,"bar").get("merchant"))
            .isEqualByComparingTo(detail.summaryValue());
    }

    /** 第十八批 EO 段 486-R4（BSM:1852）：只看一个综合体时，酒吧收入明细只逐该综合体的商户；还没有综合体的商户不出、也不报错。 */
    @Test void detailKeepsOnlyMerchantsOfTheChosenComplex() {
        BusinessDayResolver mixed=spy(days);
        doReturn("complex_a").when(mixed).projectOfMerchant("merchant_a");
        doReturn("complex_b").when(mixed).projectOfMerchant("merchant_b");
        doReturn(null).when(mixed).projectOfMerchant("merchant_none");
        JdbcAnalyticsRepository scoped=new JdbcAnalyticsRepository(jdbc,new ObjectMapper(),mixed);
        ReflectionTestUtils.setField(scoped,"barRevenueSources",sources);
        when(jdbc.queryForList(anyString(),any(SqlParameterSource.class),eq(String.class))).thenReturn(List.of("merchant_a","merchant_b","merchant_none"));
        for(String merchant:List.of("merchant_a","merchant_b","merchant_none"))when(sources.completedCollections(eq(merchant),any(),any())).thenReturn(List.of(
            new CollectionRevenue("bill_"+merchant,merchant,"project",from,10000,8000L,1000,1000,"confirmed",List.of())));
        var detail=scoped.barSettlementRevenueDetail(from,to,10,0,List.of("complex_b"));
        assertThat(detail.rows()).extracting(row->row.get("merchantId")).containsExactly("merchant_b");
        assertThat(detail.summaryValue()).isEqualByComparingTo("8000");
        assertThat(scoped.barSettlementRevenueDetail(from,to,10,0,null).totalRows()).isEqualTo(3);
    }

    @Test void refundsCountOnlyConfirmedGoodsAndRetainOriginalReceiptAmount() {
        ReflectionTestUtils.setField(repository,"barRevenueSources",sources);
        when(jdbc.queryForList(anyString(),any(SqlParameterSource.class),eq(String.class))).thenReturn(List.of("merchant"));
        when(sources.completedGoodsRefunds("merchant",from,to)).thenReturn(List.of(
            new GoodsRefund("a","bill","merchant",from,400L,"confirmed"),
            new GoodsRefund("b","bill","merchant",from,null,"pending")));
        assertThat(repository.sumBarRefundCentsByMerchant(day,"bar").get("merchant")).isEqualByComparingTo("400");
        verify(sources).completedGoodsRefunds("merchant",from,to);
    }
}
