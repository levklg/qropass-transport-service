package com.qropass.transport.schedulepublication;

import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.PublishedSchedule;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.StopTime;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.Receipt;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.digest;

/** Общая внутренняя проверка снимка. Не является источником полномочий или публичным API. */
final class ScheduleSnapshotVerifier {
    private final JdbcTemplate jdbc;

    ScheduleSnapshotVerifier(JdbcTemplate jdbc) {
        this.jdbc=Objects.requireNonNull(jdbc);
    }

    /** Ожидаемые данные после отдельной проверки полномочий вызывающим сервисом. */
    record DataScope(UUID tenantId,String sourceNamespace,UUID carrierLegalEntityId) {}

    /** Стабильная идентичность датированного рейса B-02/B-03/B-04. */
    static UUID tripId(UUID revisionId,String templateKey,LocalDate date) {
        return UUID.nameUUIDFromBytes(("QRP-B02-DATED|"+revisionId+"|"+templateKey+"|"+date)
            .getBytes(StandardCharsets.UTF_8));
    }

    record CatalogStop(UUID occurrenceId,int sequence,boolean pickup,boolean dropoff,Long meters) {}

    List<CatalogStop> catalogStops(UUID version) {
        return jdbc.query("SELECT id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters " +
            "FROM stop_occurrence WHERE pattern_version_id=? ORDER BY sequence_number",
            (rs,n)->new CatalogStop(rs.getObject(1,UUID.class),rs.getInt(2),rs.getBoolean(3),
                rs.getBoolean(4),rs.getObject(5,Long.class)),version);
    }

    static List<StopTime> times(PublishedSchedule e) {
        if(e.stopTimes()!=null) return e.stopTimes();
        return List.of(new StopTime(e.boardOccurrence(),null,e.departure()),
            new StopTime(e.alightOccurrence(),e.arrival(),null));
    }

    private static boolean precise(LocalTime time) {
        return time==null || time.getNano()%1000==0;
    }

    /** Проверяет полный ряд и факты для всех участков, включая промежуточные остановки. */
    static void validateStops(List<CatalogStop> catalog,List<StopTime> times) {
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

    static void validateContent(PublishedSchedule e,DataScope scope) {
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

    static void safeKey(String value) {
        if(value==null || !value.matches("[A-Za-z0-9._-]{1,64}"))
            throw new SecurityException("Недопустимый идентификатор расписания");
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

    record VerifiedRevision(PublishedSchedule source,Receipt receipt,String carrierEvidence,
            List<CatalogStop> catalog,List<StopTime> times,String digestProfile) {}

    /** Проверяет согласованность полного сохранённого снимка и receipt; не аутентифицирует источник. */
    VerifiedRevision verifyPersisted(DataScope scope,String key,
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
        return new VerifiedRevision(modernMatch?modern:legacy,receipts.get(0),h.carrierEvidence(),List.copyOf(catalog),List.copyOf(times),
            modernMatch?"QRP-SUB-P1-B03-1":"QRP-SUB-P1-B02-1");
    }

}
