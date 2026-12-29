package com.qropass.transport.schedulepublication;

import com.qropass.transport.service.TransportPublicationService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B-02: application-layer адаптер к существующему опубликованному Transport Catalog.
 * Не является открытым API, контроллером, listener или автоматически активируемым бинoм.
 * Без TrustScheduleAuthority вызов невозможен. Реальный источник/аутентификация отдельно.
 */
public final class SchedulePublicationApplicationService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransportPublicationService existingPublisher;
    private final TrustedScheduleAuthority authority;

    public SchedulePublicationApplicationService(JdbcTemplate jdbc, TransactionTemplate transactions,
            TransportPublicationService existingPublisher, TrustedScheduleAuthority authority) {
        this.jdbc=Objects.requireNonNull(jdbc);
        this.transactions=Objects.requireNonNull(transactions);
        this.existingPublisher=Objects.requireNonNull(existingPublisher);
        this.authority=Objects.requireNonNull(authority);
    }

    /** Входные метаданные от внешнего источника; заявленные scope-поля НЕ являются authority. */
    public record PublishedSchedule(
        UUID claimedTenant, String claimedSource, UUID claimedCarrier,
        String scheduleKey, long sourceRevision, String claimedDigest,
        UUID patternVersionId, String patternFingerprint, String templateKey,
        LocalDate validFrom, LocalDate validUntil, String timezone, String state,
        UUID boardOccurrence, UUID alightOccurrence, LocalTime departure, LocalTime arrival) {}

    /** Неизменяемая квитанция приёма в собственной БД Transport. */
    public record Receipt(UUID receiptId, UUID revisionId, String digest) {}

    /** Ответ без цены, разрешения продажи, фактического автобуса и публичного wire contract. */
    public record SelectedTrip(UUID tripId, UUID revisionId, UUID receiptId,
        UUID patternVersionId, String fingerprint, UUID plannedCarrierId,
        String carrierEvidence, String sourceDigest, UUID boarding, UUID alighting,
        LocalDate serviceDate, LocalTime departure, LocalTime arrival, long distanceMeters) {}

    /** Одна транзакция: проверка authority, неизменяемая ревизия, stop-time и durable receipt. */
    public Receipt publish(PublishedSchedule request) {
        var scope=authority.requireVerifiedScope();
        if(scope==null) throw new SecurityException("Неподтверждённый источник публикации");
        validate(request,scope);
        return transactions.execute(status -> persist(request,scope));
    }

    /** Поиск только для текущего проверенного tenant/source; cancelled/stale не раскрывается. */
    public SelectedTrip select(String scheduleKey, LocalDate date, UUID board, UUID alight) {
        var scope=authority.requireVerifiedScope();
        if(scope==null) throw new SecurityException("Неподтверждённый источник чтения");
        safeKey(scheduleKey); Objects.requireNonNull(date); Objects.requireNonNull(board); Objects.requireNonNull(alight);
        if(board.equals(alight)) throw new SecurityException("Неупорядоченный участок");
        return transactions.execute(status -> selectCurrent(scope,scheduleKey,date,board,alight));
    }

    private void validate(PublishedSchedule e,TrustedScheduleAuthority.VerifiedScope scope) {
        if(e==null || !scope.tenantId().equals(e.claimedTenant())
                || !scope.sourceNamespace().equals(e.claimedSource())
                || !scope.carrierLegalEntityId().equals(e.claimedCarrier()))
            throw new SecurityException("Область источника не совпадает с доверенной");
        safeKey(e.scheduleKey()); safeKey(e.templateKey());
        if(e.sourceRevision()<1 || e.patternVersionId()==null || e.boardOccurrence()==null
                || e.alightOccurrence()==null || e.boardOccurrence().equals(e.alightOccurrence())
                || e.patternFingerprint()==null || !e.patternFingerprint().matches("sha256:[0-9a-f]{64}")
                || e.validFrom()==null || e.validUntil()==null || !e.validFrom().isBefore(e.validUntil())
                || !"Europe/Prague".equals(e.timezone())
                || !("PUBLISHED".equals(e.state()) || "CANCELLED".equals(e.state()))
                || e.departure()==null || e.arrival()==null || !e.departure().isBefore(e.arrival()))
            throw new SecurityException("Недопустимый снимок расписания");
        if(e.claimedDigest()==null || !e.claimedDigest().equals(digest(e)))
            throw new SecurityException("Неверный digest источника");
    }

    /** Серверное каноническое вычисление не зависит от строкового digest в запросе. */
    public static String digest(PublishedSchedule e) {
        Objects.requireNonNull(e);
        // Поля канонизированы форматом UUID/ISO и запретом символов вне safeKey.
        String canonical=String.join("|", "QRP-SUB-P1-B02-1", e.claimedTenant().toString(),
            e.claimedSource(),e.claimedCarrier().toString(),e.scheduleKey(),
            Long.toString(e.sourceRevision()),e.patternVersionId().toString(),
            e.patternFingerprint(),e.templateKey(),e.validFrom().toString(),
            e.validUntil().toString(),e.timezone(),e.state(),
            e.boardOccurrence().toString(),e.alightOccurrence().toString(),
            e.departure().toString(),e.arrival().toString());
        try {
            return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException problem) { throw new IllegalStateException("SHA-256 недоступен",problem); }
    }

    private static void safeKey(String value) {
        if(value==null || !value.matches("[A-Za-z0-9._-]{1,64}"))
            throw new SecurityException("Недопустимый идентификатор расписания");
    }

    private Receipt persist(PublishedSchedule e,TrustedScheduleAuthority.VerifiedScope scope) {
        // Сериализация ревизий одного внешнего key в PostgreSQL, независимо от версии каталога.
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try(PreparedStatement p=connection.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
                p.setString(1,scope.tenantId()+"|"+scope.sourceNamespace()+"|"+e.scheduleKey());
                p.execute();
            }
            return null;
        });
        List<Object[]> previous=jdbc.query("SELECT id,source_revision,source_digest,pattern_version_id,"+
            "planned_carrier_id,template_key FROM suburban_schedule_revision " +
            "WHERE tenant_id=? AND source_namespace=? AND schedule_key=? " +
            "ORDER BY source_revision DESC LIMIT 1",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),
                rs.getObject(4,UUID.class),rs.getObject(5,UUID.class),rs.getString(6)},
            scope.tenantId(),scope.sourceNamespace(),e.scheduleKey());
        Object[] latest=previous.isEmpty()?null:previous.get(0);
        if(latest!=null && e.sourceRevision()==(long)latest[1]) {
            if(!e.claimedDigest().equals(latest[2])) throw new SecurityException("Конфликт digest ревизии");
            return jdbc.queryForObject("SELECT id,revision_id,source_digest FROM suburban_schedule_receipt WHERE revision_id=?",
                (rs,n)->new Receipt(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)),latest[0]);
        }
        if(e.sourceRevision()!=(latest==null?1:((long)latest[1])+1))
            throw new SecurityException("Устаревшая или пропущенная ревизия");
        if(latest!=null && (!latest[3].equals(e.patternVersionId())
                || !latest[4].equals(scope.carrierLegalEntityId())
                || !latest[5].equals(e.templateKey())))
            throw new SecurityException("Подмена идентичности расписания");

        List<Object[]> proof=jdbc.query("SELECT v.legal_entity_id,v.status,v.content_fingerprint,"+
            "d.route_id,v.effective_from,v.effective_until FROM route_pattern_version v " +
            "JOIN route_pattern p ON p.id=v.pattern_id " +
            "JOIN route_direction d ON d.id=p.direction_id WHERE v.id=?",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getObject(4,UUID.class),rs.getTimestamp(5),rs.getTimestamp(6)},e.patternVersionId());
        if(proof.size()!=1) throw new SecurityException("Версия каталога отсутствует");
        Object[] p=proof.get(0);
        if(!scope.carrierLegalEntityId().equals(p[0]) || !"PUBLISHED".equals(p[1])
                || !e.patternFingerprint().equals(p[2]))
            throw new SecurityException("Непроверенная версия или перевозчик");
        String computed=jdbc.queryForObject("SELECT transport_canonical_fingerprint(?)",String.class,e.patternVersionId());
        if(!e.patternFingerprint().equals(computed)) throw new SecurityException("Fingerprint каталога изменён");
        // Переиспользуем существующую idempotent публикацию, не внедряя второй publisher.
        existingPublisher.publish(e.patternVersionId(),null,e.patternFingerprint());
        Instant serviceAt=e.validFrom().atStartOfDay(ZoneId.of(e.timezone())).toInstant();
        Instant endAt=e.validUntil().atStartOfDay(ZoneId.of(e.timezone())).toInstant();
        if(p[4]==null || ((java.sql.Timestamp)p[4]).toInstant().isAfter(serviceAt)
                || p[5]!=null && ((java.sql.Timestamp)p[5]).toInstant().isBefore(endAt))
            throw new SecurityException("Версия вне допустимого срока");
        List<String> carrierProof=jdbc.query(
            "SELECT evidence_reference FROM operator_assignment WHERE route_id=? AND legal_entity_id=? " +
            "AND role='CARRIER' AND status='VERIFIED' AND valid_from<=? " +
            "AND (valid_until IS NULL OR valid_until>=?) " +
            "AND evidence_reference IS NOT NULL AND btrim(evidence_reference)<>'' " +
            "ORDER BY id LIMIT 1",
            (rs,n)->rs.getString(1),p[3],scope.carrierLegalEntityId(),
            java.sql.Timestamp.from(serviceAt),java.sql.Timestamp.from(endAt));
        if(carrierProof.isEmpty()) throw new SecurityException("Перевозчик не подтверждён назначением");
        List<Object[]> stops=jdbc.query("SELECT id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters " +
            "FROM stop_occurrence WHERE pattern_version_id=? ORDER BY sequence_number",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getInt(2),rs.getBoolean(3),
                rs.getBoolean(4),rs.getObject(5,Long.class)},e.patternVersionId());
        if(stops.size()!=2 || !e.boardOccurrence().equals(stops.get(0)[0])
                || !e.alightOccurrence().equals(stops.get(1)[0])
                || !(boolean)stops.get(0)[2] || !(boolean)stops.get(1)[3]
                || stops.get(0)[4]==null || stops.get(1)[4]==null
                || (long)stops.get(1)[4]<(long)stops.get(0)[4])
            throw new SecurityException("Недопустимые вхождения остановок");
        UUID revisionId=UUID.randomUUID(),receiptId=UUID.randomUUID();
        jdbc.update("INSERT INTO suburban_schedule_revision(id,tenant_id,source_namespace,schedule_key,"+
            "source_revision,source_digest,pattern_version_id,pattern_fingerprint,planned_carrier_id,"+
            "carrier_evidence_reference,template_key,valid_from,valid_until,timezone,state,predecessor_id) " +
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            revisionId,scope.tenantId(),scope.sourceNamespace(),e.scheduleKey(),
            e.sourceRevision(),e.claimedDigest(),e.patternVersionId(),e.patternFingerprint(),
            scope.carrierLegalEntityId(),carrierProof.get(0),e.templateKey(),e.validFrom(),e.validUntil(),
            e.timezone(),e.state(),latest==null?null:latest[0]);
        jdbc.update("INSERT INTO suburban_schedule_stop(revision_id,occurrence_id,sequence_number,departure_time) "+
            "VALUES (?,?,1,?)",revisionId,e.boardOccurrence(),e.departure());
        jdbc.update("INSERT INTO suburban_schedule_stop(revision_id,occurrence_id,sequence_number,arrival_time) "+
            "VALUES (?,?,2,?)",revisionId,e.alightOccurrence(),e.arrival());
        jdbc.update("INSERT INTO suburban_schedule_receipt(id,revision_id,source_digest) VALUES(?,?,?)",
            receiptId,revisionId,e.claimedDigest());
        return new Receipt(receiptId,revisionId,e.claimedDigest());
    }

    private SelectedTrip selectCurrent(TrustedScheduleAuthority.VerifiedScope scope,String key,
            LocalDate date,UUID boarding,UUID alighting) {
        List<Object[]> rows=jdbc.query("SELECT r.id,r.pattern_version_id,r.pattern_fingerprint,"+
            "r.planned_carrier_id,r.source_digest,r.template_key,r.state,r.timezone,"+
            "p.id,r.carrier_evidence_reference FROM suburban_schedule_revision r JOIN suburban_schedule_receipt p ON p.revision_id=r.id " +
            "WHERE r.tenant_id=? AND r.source_namespace=? AND r.schedule_key=? " +
            "AND r.planned_carrier_id=? ORDER BY r.source_revision DESC LIMIT 1",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
                rs.getString(3),rs.getObject(4,UUID.class),rs.getString(5),rs.getString(6),
                rs.getString(7),rs.getString(8),rs.getObject(9,UUID.class),rs.getString(10)},
            scope.tenantId(),scope.sourceNamespace(),key,scope.carrierLegalEntityId());
        if(rows.size()!=1 || !"PUBLISHED".equals(rows.get(0)[6]))
            throw new SecurityException("Действующий рейс не опубликован");
        Object[] r=rows.get(0);
        Boolean applicable=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM suburban_schedule_revision " +
            "WHERE id=? AND valid_from<=? AND valid_until>?)",Boolean.class,r[0],date,date);
        if(!Boolean.TRUE.equals(applicable)) throw new SecurityException("Дата не входит в расписание");
        List<Object[]> stops=jdbc.query("SELECT s.occurrence_id,s.sequence_number,s.arrival_time,"+
            "s.departure_time,o.pickup_allowed,o.dropoff_allowed,o.distance_meters " +
            "FROM suburban_schedule_stop s JOIN stop_occurrence o ON o.id=s.occurrence_id " +
            "WHERE s.revision_id=? AND o.pattern_version_id=? ORDER BY s.sequence_number",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getInt(2),rs.getTime(3),
                rs.getTime(4),rs.getBoolean(5),rs.getBoolean(6),rs.getObject(7,Long.class)},r[0],r[1]);
        if(stops.size()!=2 || !boarding.equals(stops.get(0)[0]) || !alighting.equals(stops.get(1)[0])
                || !(boolean)stops.get(0)[4] || !(boolean)stops.get(1)[5]
                || stops.get(0)[3]==null || stops.get(1)[2]==null
                || stops.get(0)[6]==null || stops.get(1)[6]==null)
            throw new SecurityException("Участок не доказан");
        long distance=(long)stops.get(1)[6]-(long)stops.get(0)[6];
        if(distance<0) throw new SecurityException("Отрицательное расстояние");
        UUID tripId=UUID.nameUUIDFromBytes(("QRP-B02-DATED|"+r[0]+"|"+r[5]+"|"+date)
            .getBytes(StandardCharsets.UTF_8));
        return new SelectedTrip(tripId,(UUID)r[0],(UUID)r[8],(UUID)r[1],(String)r[2],
            (UUID)r[3],(String)r[9],(String)r[4],boarding,alighting,date,
            ((java.sql.Time)stops.get(0)[3]).toLocalTime(),
            ((java.sql.Time)stops.get(1)[2]).toLocalTime(),distance);
    }
}
