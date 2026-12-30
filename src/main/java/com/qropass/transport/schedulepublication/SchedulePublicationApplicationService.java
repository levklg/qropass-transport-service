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
 * B-02/B-03/B-04: application-layer адаптер к существующему опубликованному Transport Catalog.
 * Не является открытым API, контроллером, listener или автоматически активируемым бинoм.
 * Без TrustedScheduleAuthority вызов невозможен. Реальный источник/аутентификация отдельно.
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

    /** Время одного вхождения в порядке опубликованного каталога, в пределах одних суток. */
    public record StopTime(UUID occurrenceId, LocalTime arrival, LocalTime departure) {}

    /** Входные метаданные от внешнего источника; заявленные scope-поля НЕ являются authority. */
    public record PublishedSchedule(
        UUID claimedTenant, String claimedSource, UUID claimedCarrier,
        String scheduleKey, long sourceRevision, String claimedDigest,
        UUID patternVersionId, String patternFingerprint, String templateKey,
        LocalDate validFrom, LocalDate validUntil, String timezone, String state,
        UUID boardOccurrence, UUID alightOccurrence, LocalTime departure, LocalTime arrival,
        List<StopTime> stopTimes) {
        public PublishedSchedule {
            if(stopTimes!=null) stopTimes=List.copyOf(stopTimes);
        }

        /** B-02: сохраняет прежний формат запроса и digest для двух остановок. */
        public PublishedSchedule(UUID claimedTenant, String claimedSource, UUID claimedCarrier,
                String scheduleKey, long sourceRevision, String claimedDigest,
                UUID patternVersionId, String patternFingerprint, String templateKey,
                LocalDate validFrom, LocalDate validUntil, String timezone, String state,
                UUID boardOccurrence, UUID alightOccurrence, LocalTime departure, LocalTime arrival) {
            this(claimedTenant,claimedSource,claimedCarrier,scheduleKey,sourceRevision,claimedDigest,
                patternVersionId,patternFingerprint,templateKey,validFrom,validUntil,timezone,state,
                boardOccurrence,alightOccurrence,departure,arrival,null);
        }

        /** B-03: полный упорядоченный ряд, без дублирующих границ B-02. */
        public PublishedSchedule(UUID claimedTenant, String claimedSource, UUID claimedCarrier,
                String scheduleKey, long sourceRevision, String claimedDigest,
                UUID patternVersionId, String patternFingerprint, String templateKey,
                LocalDate validFrom, LocalDate validUntil, String timezone, String state,
                List<StopTime> stopTimes) {
            this(claimedTenant,claimedSource,claimedCarrier,scheduleKey,sourceRevision,claimedDigest,
                patternVersionId,patternFingerprint,templateKey,validFrom,validUntil,timezone,state,
                null,null,null,null,Objects.requireNonNull(stopTimes));
        }
    }

    private record CatalogStop(UUID occurrenceId,int sequence,boolean pickup,boolean dropoff,Long meters) {}

    private List<CatalogStop> catalogStops(UUID version) {
        return jdbc.query("SELECT id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters " +
            "FROM stop_occurrence WHERE pattern_version_id=? ORDER BY sequence_number",
            (rs,n)->new CatalogStop(rs.getObject(1,UUID.class),rs.getInt(2),rs.getBoolean(3),
                rs.getBoolean(4),rs.getObject(5,Long.class)),version);
    }

    private static List<StopTime> times(PublishedSchedule e) {
        if(e.stopTimes()!=null) return e.stopTimes();
        return List.of(new StopTime(e.boardOccurrence(),null,e.departure()),
            new StopTime(e.alightOccurrence(),e.arrival(),null));
    }

    private static boolean precise(LocalTime time) {
        return time==null || time.getNano()%1000==0;
    }

    /** Проверяет полный ряд и факты для всех участков, включая промежуточные остановки. */
    private static void validateStops(List<CatalogStop> catalog,List<StopTime> times) {
        if(catalog.size()<2 || catalog.size()!=times.size())
            throw new SecurityException("Неполный ряд остановок");
        long previousMeters=-1;
        LocalTime previousDeparture=null;
        for(int i=0;i<catalog.size();i++) {
            CatalogStop c=catalog.get(i);
            StopTime t=times.get(i);
            if(c.sequence()!=i+1 || !c.occurrenceId().equals(t.occurrenceId())
                    || c.meters()==null || c.meters()<0 || c.meters()<previousMeters
                    || !precise(t.arrival()) || !precise(t.departure())
                    || (i==0 ? t.arrival()!=null : t.arrival()==null)
                    || (i==catalog.size()-1 ? t.departure()!=null : t.departure()==null)
                    || (previousDeparture!=null && !previousDeparture.isBefore(t.arrival()))
                    || (t.arrival()!=null && t.departure()!=null && t.departure().isBefore(t.arrival())))
                throw new SecurityException("Недопустимый ряд остановок или времени");
            previousMeters=c.meters();
            previousDeparture=t.departure();
        }
    }

    /** Неизменяемая квитанция приёма в собственной БД Transport. */
    public record Receipt(UUID receiptId, UUID revisionId, String digest) {}

    /** Ответ без цены, разрешения продажи, фактического автобуса и публичного wire contract. */
    public record SelectedTrip(UUID tripId, UUID revisionId, UUID receiptId,
        UUID patternVersionId, String fingerprint, UUID plannedCarrierId,
        String carrierEvidence, String sourceDigest, UUID boarding, UUID alighting,
        LocalDate serviceDate, LocalTime departure, LocalTime arrival, long distanceMeters, String timezone) {}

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
        validateContent(e,scope);
        if(e.claimedDigest()==null || !e.claimedDigest().equals(digest(e)))
            throw new SecurityException("Неверный digest источника");
    }

    private void validateContent(PublishedSchedule e,TrustedScheduleAuthority.VerifiedScope scope) {
        if(e==null || !scope.tenantId().equals(e.claimedTenant())
                || !scope.sourceNamespace().equals(e.claimedSource())
                || !scope.carrierLegalEntityId().equals(e.claimedCarrier()))
            throw new SecurityException("Область источника не совпадает с доверенной");
        safeKey(e.scheduleKey()); safeKey(e.templateKey());
        if(e.sourceRevision()<1 || e.patternVersionId()==null
                || e.patternFingerprint()==null || !e.patternFingerprint().matches("sha256:[0-9a-f]{64}")
                || e.validFrom()==null || e.validUntil()==null || !e.validFrom().isBefore(e.validUntil())
                || !"Europe/Prague".equals(e.timezone())
                || !("PUBLISHED".equals(e.state()) || "CANCELLED".equals(e.state())))
            throw new SecurityException("Недопустимый снимок расписания");
        if(e.stopTimes()==null) {
            if(e.boardOccurrence()==null || e.alightOccurrence()==null
                    || e.boardOccurrence().equals(e.alightOccurrence())
                    || e.departure()==null || e.arrival()==null || !e.departure().isBefore(e.arrival()))
                throw new SecurityException("Недопустимые границы B-02");
        } else {
            if(e.boardOccurrence()!=null || e.alightOccurrence()!=null || e.departure()!=null || e.arrival()!=null
                    || e.stopTimes().size()<2 || e.stopTimes().stream().anyMatch(t->t.occurrenceId()==null))
                throw new SecurityException("Недопустимый ряд B-03");
        }
    }

    /** Серверное каноническое вычисление не зависит от строкового digest в запросе. */
    public static String digest(PublishedSchedule e) {
        Objects.requireNonNull(e);
        // Поля канонизированы форматом UUID/ISO и запретом символов вне safeKey.
        String header=String.join("|", e.stopTimes()==null?"QRP-SUB-P1-B02-1":"QRP-SUB-P1-B03-1",
            e.claimedTenant().toString(),e.claimedSource(),e.claimedCarrier().toString(),e.scheduleKey(),
            Long.toString(e.sourceRevision()),e.patternVersionId().toString(),
            e.patternFingerprint(),e.templateKey(),e.validFrom().toString(),
            e.validUntil().toString(),e.timezone(),e.state());
        String canonical;
        if(e.stopTimes()==null) {
            canonical=String.join("|",header,e.boardOccurrence().toString(),e.alightOccurrence().toString(),
                e.departure().toString(),e.arrival().toString());
        } else {
            StringBuilder payload=new StringBuilder(header).append('|').append(e.stopTimes().size());
            for(StopTime t:e.stopTimes()) {
                payload.append('|').append(t.occurrenceId())
                    .append('|').append(t.arrival()==null?"-":t.arrival())
                    .append('|').append(t.departure()==null?"-":t.departure());
            }
            canonical=payload.toString();
        }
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
            VerifiedRevision verified=verifyPersisted(scope,e.scheduleKey(),(UUID)latest[0],e.sourceRevision());
            if(!e.claimedDigest().equals(verified.receipt().digest())
                    || (e.stopTimes()==null)!=(verified.source().stopTimes()==null))
                throw new SecurityException("Конфликт формата или digest ревизии");
            return verified.receipt();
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
        List<CatalogStop> catalog=catalogStops(e.patternVersionId());
        List<StopTime> times=times(e);
        validateStops(catalog,times);
        if(e.stopTimes()==null && (catalog.size()!=2 || !catalog.get(0).pickup()
                || !catalog.get(1).dropoff()))
            throw new SecurityException("Недопустимые вхождения B-02");
        UUID revisionId=UUID.randomUUID(),receiptId=UUID.randomUUID();
        jdbc.update("INSERT INTO suburban_schedule_revision(id,tenant_id,source_namespace,schedule_key,"+
            "source_revision,source_digest,pattern_version_id,pattern_fingerprint,planned_carrier_id,"+
            "carrier_evidence_reference,template_key,valid_from,valid_until,timezone,state,predecessor_id) " +
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            revisionId,scope.tenantId(),scope.sourceNamespace(),e.scheduleKey(),
            e.sourceRevision(),e.claimedDigest(),e.patternVersionId(),e.patternFingerprint(),
            scope.carrierLegalEntityId(),carrierProof.get(0),e.templateKey(),e.validFrom(),e.validUntil(),
            e.timezone(),e.state(),latest==null?null:latest[0]);
        for(int i=0;i<times.size();i++) {
            StopTime t=times.get(i);
            jdbc.update("INSERT INTO suburban_schedule_stop(revision_id,occurrence_id,sequence_number,"+
                "arrival_time,departure_time) VALUES (?,?,?,?,?)",
                revisionId,t.occurrenceId(),i+1,t.arrival(),t.departure());
        }
        jdbc.update("INSERT INTO suburban_schedule_receipt(id,revision_id,source_digest) VALUES(?,?,?)",
            receiptId,revisionId,e.claimedDigest());
        return new Receipt(receiptId,revisionId,e.claimedDigest());
    }

    /** Поля канонического заголовка читаются только из сохранённой ревизии. */
    private record PersistedHeader(UUID tenant,String source,UUID carrier,String key,long revision,
            String digest,UUID version,String fingerprint,String template,LocalDate from,LocalDate until,
            String timezone,String state,String carrierEvidence) {
        PublishedSchedule modern(List<StopTime> times) {
            return new PublishedSchedule(tenant,source,carrier,key,revision,digest,version,fingerprint,
                template,from,until,timezone,state,times);
        }
        PublishedSchedule legacy(List<StopTime> times) {
            return new PublishedSchedule(tenant,source,carrier,key,revision,digest,version,fingerprint,
                template,from,until,timezone,state,times.get(0).occurrenceId(),times.get(1).occurrenceId(),
                times.get(0).departure(),times.get(1).arrival());
        }
    }

    private record VerifiedRevision(PublishedSchedule source,Receipt receipt,String carrierEvidence,
            List<CatalogStop> catalog,List<StopTime> times) {}

    /** Проверяет согласованность полного сохранённого снимка и receipt; не аутентифицирует источник. */
    private VerifiedRevision verifyPersisted(TrustedScheduleAuthority.VerifiedScope scope,String key,
            UUID revisionId,long expectedRevision) {
        List<PersistedHeader> rows=jdbc.query("SELECT tenant_id,source_namespace,planned_carrier_id,"+
            "schedule_key,source_revision,source_digest,pattern_version_id,pattern_fingerprint,template_key,"+
            "valid_from,valid_until,timezone,state,carrier_evidence_reference FROM suburban_schedule_revision WHERE id=?",
            (rs,n)->new PersistedHeader(rs.getObject(1,UUID.class),rs.getString(2),rs.getObject(3,UUID.class),
                rs.getString(4),rs.getLong(5),rs.getString(6),rs.getObject(7,UUID.class),rs.getString(8),
                rs.getString(9),rs.getObject(10,LocalDate.class),rs.getObject(11,LocalDate.class),
                rs.getString(12),rs.getString(13),rs.getString(14)),revisionId);
        if(rows.size()!=1) throw new SecurityException("Ревизия расписания не доказана");
        PersistedHeader h=rows.get(0);
        if(!key.equals(h.key()) || expectedRevision!=h.revision()
                || h.digest()==null || !h.digest().matches("sha256:[0-9a-f]{64}")
                || h.carrierEvidence()==null || h.carrierEvidence().isBlank())
            throw new SecurityException("Недопустимый сохранённый заголовок");
        List<Receipt> receipts=jdbc.query("SELECT id,revision_id,source_digest FROM suburban_schedule_receipt WHERE revision_id=?",
            (rs,n)->new Receipt(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3)),revisionId);
        if(receipts.size()!=1 || receipts.get(0).receiptId()==null
                || !revisionId.equals(receipts.get(0).revisionId()) || !h.digest().equals(receipts.get(0).digest()))
            throw new SecurityException("Квитанция не доказана");
        List<StopTime> times=jdbc.query("SELECT occurrence_id,sequence_number,arrival_time,departure_time,day_offset "+
            "FROM suburban_schedule_stop WHERE revision_id=? ORDER BY sequence_number",
            (rs,n)-> {
                if(rs.getInt(2)!=n+1 || rs.getInt(5)!=0)
                    throw new SecurityException("Неподдерживаемый ряд времени");
                return new StopTime(rs.getObject(1,UUID.class),rs.getObject(3,LocalTime.class),
                    rs.getObject(4,LocalTime.class));
            },revisionId);
        PublishedSchedule modern=h.modern(times);
        validateContent(modern,scope);
        List<CatalogStop> catalog=catalogStops(h.version());
        validateStops(catalog,times);
        Boolean published=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM route_pattern_version "+
            "WHERE id=? AND status='PUBLISHED' AND legal_entity_id=? AND content_fingerprint=?)",
            Boolean.class,h.version(),h.carrier(),h.fingerprint());
        String computed=jdbc.queryForObject("SELECT transport_canonical_fingerprint(?)",String.class,h.version());
        if(!Boolean.TRUE.equals(published) || !h.fingerprint().equals(computed))
            throw new SecurityException("Fingerprint каталога изменён");

        // Формат не хранится в V3: проверяем обе допустимые канонические формы без эвристики по числу остановок.
        boolean modernMatch=h.digest().equals(digest(modern));
        PublishedSchedule legacy=null;
        if(catalog.size()==2 && catalog.get(0).pickup() && catalog.get(1).dropoff()) {
            legacy=h.legacy(times);
            validateContent(legacy,scope);
        }
        boolean legacyMatch=legacy!=null && h.digest().equals(digest(legacy));
        if(modernMatch==legacyMatch)
            throw new SecurityException("Сохранённое содержимое не соответствует единственному digest");
        return new VerifiedRevision(modernMatch?modern:legacy,receipts.get(0),h.carrierEvidence(),catalog,times);
    }

    private SelectedTrip selectCurrent(TrustedScheduleAuthority.VerifiedScope scope,String key,
            LocalDate date,UUID boarding,UUID alighting) {
        List<Object[]> rows=jdbc.query("SELECT id,source_revision FROM suburban_schedule_revision "+
            "WHERE tenant_id=? AND source_namespace=? AND schedule_key=? "+
            "ORDER BY source_revision DESC LIMIT 1",
            (rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getLong(2)},
            scope.tenantId(),scope.sourceNamespace(),key);
        if(rows.size()!=1) throw new SecurityException("Действующий рейс не опубликован");
        VerifiedRevision verified=verifyPersisted(scope,key,(UUID)rows.get(0)[0],(long)rows.get(0)[1]);
        PublishedSchedule e=verified.source();
        if(!"PUBLISHED".equals(e.state())) throw new SecurityException("Действующий рейс не опубликован");
        if(date.isBefore(e.validFrom()) || !date.isBefore(e.validUntil()))
            throw new SecurityException("Дата не входит в расписание");
        List<CatalogStop> catalog=verified.catalog();
        List<StopTime> times=verified.times();
        int boardIndex=-1,alightIndex=-1;
        for(int i=0;i<catalog.size();i++) {
            if(boarding.equals(catalog.get(i).occurrenceId())) boardIndex=i;
            if(alighting.equals(catalog.get(i).occurrenceId())) alightIndex=i;
        }
        if(boardIndex<0 || alightIndex<=boardIndex || !catalog.get(boardIndex).pickup()
                || !catalog.get(alightIndex).dropoff())
            throw new SecurityException("Участок не доказан");
        long distance=catalog.get(alightIndex).meters()-catalog.get(boardIndex).meters();
        Receipt receipt=verified.receipt();
        UUID tripId=UUID.nameUUIDFromBytes(("QRP-B02-DATED|"+receipt.revisionId()+"|"+e.templateKey()+"|"+date)
            .getBytes(StandardCharsets.UTF_8));
        return new SelectedTrip(tripId,receipt.revisionId(),receipt.receiptId(),e.patternVersionId(),e.patternFingerprint(),
            e.claimedCarrier(),verified.carrierEvidence(),receipt.digest(),boarding,alighting,date,
            times.get(boardIndex).departure(),times.get(alightIndex).arrival(),distance,e.timezone());
    }
}
