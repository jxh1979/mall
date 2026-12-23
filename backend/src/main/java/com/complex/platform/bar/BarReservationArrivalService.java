package com.complex.platform.bar;

// 文件版本：V0.01

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 EI 段第 740 条（BSM:1063「客人已到店但所选商品未达该台位最低消费、未能开台的，台位预留保持至最晚到店时间届满后顺延后台配置时长
 * （业务参数，按酒吧可配，出厂默认 1 小时，须同时配置上下限）……系统保留其到店记录，并单独记录「到店未达最低消费」原因」）：
 * 订台的到店时刻、台位保留到几时、释放原因。两列都是单列更新，订台整行保存（saveReservation）不写它们，避免拿旧记录覆盖。
 */
@Service
public class BarReservationArrivalService {

    static final String ARRIVED_MIN_SPEND_NOT_MET = "arrived_min_spend_not_met";

    private final JdbcTemplate jdbc;

    public BarReservationArrivalService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 仍占着台位、还没记过、不晚于最晚到店时间的才记；与超时作业靠订台行锁互斥。@return 这次是否记上 */
    boolean markArrived(String reservationId, Instant now) {
        Timestamp at = Timestamp.from(now);
        return jdbc.update("""
                UPDATE bar_reservations SET arrived_at = ?, updated_at = now()
                 WHERE id = ? AND status = 'reserved' AND hold_status = 'held' AND arrived_at IS NULL AND latest_arrival_at >= ?
                """, at, reservationId, at) == 1;
    }

    /** 台位保留到几时：没到店＝最晚到店时间；已到店再顺延本酒吧配置的时长（未配置按出厂 60 分钟）。 */
    Instant holdDeadline(BarReservationRecord reservation) {
        if (reservation.arrivedAt() == null) {
            return reservation.latestArrivalAt();
        }
        return reservation.latestArrivalAt().plus(Duration.ofMinutes(jdbc.queryForObject(
                "SELECT COALESCE(MAX(arrived_hold_extension_minutes), 60) FROM merchants WHERE id = ?", Long.class, reservation.barId())));
    }

    void markReleasedBelowMinSpend(String reservationId) {
        jdbc.update("UPDATE bar_reservations SET hold_release_reason = ? WHERE id = ?", ARRIVED_MIN_SPEND_NOT_MET, reservationId);
    }
}
