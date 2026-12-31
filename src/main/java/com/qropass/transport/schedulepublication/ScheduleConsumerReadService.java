package com.qropass.transport.schedulepublication;

import com.qropass.transport.schedulepublication.ScheduleSnapshotVerifier.DataScope;
import com.qropass.transport.schedulepublication.ScheduleSnapshotVerifier.VerifiedRevision;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.Grant;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.Operation;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.ReaderScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Изолированное чтение опубликованных фактов. Не является API, бинoм или разрешением продажи. */
public final class ScheduleConsumerReadService {
    private static final String REF_PREFIX="QRP-SUB-REF-1.";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTransaction;
    private final TrustedScheduleReadAuthority authority;
    private final ScheduleSnapshotVerifier verifier;
    private final Clock clock;

    /** Отдельный read-only snapshot, даже если вызывающий уже находится в другой транзакции. */
    public ScheduleConsumerReadService(JdbcTemplate jdbc,PlatformTransactionManager manager,
                                       TrustedScheduleReadAuthority authority,Clock clock) {
        this.jdbc=Objects.requireNonNull(jdbc);
        this.authority=Objects.requireNonNull(authority);
        this.clock=Objects.requireNonNull(clock);
        verifier=new ScheduleSnapshotVerifier(jdbc);
        readTransaction=new TransactionTemplate(Objects.requireNonNull(manager));
        readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        readTransaction.setReadOnly(true);
    }

    /** Фактическая область каталога, не полномочия читателя. */
    public record Scope(UUID tenantId,String sourceNamespace,UUID carrierId,UUID routeId,UUID directionId,
                        UUID patternId,UUID patternVersionId) {}
    /** Интервал БД; null until означает отсутствие конечной границы. */
    public record Window(Instant from,Instant until) {}
    public record Publication(long sourceRevision,UUID revisionId,UUID receiptId,String digestProfile,
                              String sourceDigest,String catalogueFingerprint) {}
    public record Occurrence(UUID occurrenceId,int order,boolean pickup,boolean dropoff,
                             long cumulativeMeters,LocalTime arrival,LocalTime departure) {}
    /** Полные факты рейса из одного снимка БД. */
    public record DatedTrip(Scope scope,String scheduleKey,String templateKey,String tripSelectionRef,UUID tripId,
                            Publication publication,LocalDate serviceDate,LocalDate validFrom,LocalDate validUntil,
                            String timezone,Window catalogueValidity,String plannedCarrierEvidence,
                            List<Occurrence> occurrences) {
        public DatedTrip { occurrences=List.copyOf(occurrences); }
    }
    /** Фактическая строка назначения. Версия назначения в V1 отсутствует. */
    public record Assignment(UUID id,UUID carrierId,String evidenceRef,Window validity) {}
    /** Выбранный участок; цена, коммерческий proof и версия назначения здесь отсутствуют. */
    public record SelectedSegment(DatedTrip trip,Occurrence boarding,Occurrence alighting,long distanceMeters,
                                  Instant departureAt,Instant arrivalAt,Assignment assignment) {}
    private record Candidate(UUID revisionId,long revision,String key,Grant grant) {}
    private record Catalogue(UUID routeId,UUID directionId,UUID patternId,Window validity) {}

    /** Детерминированный список; повреждённый или неприменимый кандидат пропускается без отката к прежнему. */
    public List<DatedTrip> discover(UUID routeId,UUID directionId,LocalDate date) {
        List<Grant> grants=grants(Operation.DISCOVER,routeId,directionId,date);
        return inReadSnapshot(()-> {
            List<DatedTrip> result=new ArrayList<>();
            for(Grant grant:grants) {
                for(Candidate c:candidates(grant,date,null)) {
                    try {
                        DatedTrip trip=load(c,date);
                        // Для списка проверяем окно целого рейса; для select — выбранного участка.
                        var first=trip.occurrences().get(0);
                        var last=trip.occurrences().get(trip.occurrences().size()-1);
                        assignment(trip,instant(trip,first.departure()),instant(trip,last.arrival()));
                        result.add(trip);
                    } catch(SecurityException invalid) {
                        // Никакие факты этого кандидата не выдаются, предыдущая ревизия не запрашивается.
                    }
                }
            }
            result.sort(Comparator.comparing((DatedTrip t)->t.occurrences().get(0).departure())
                .thenComparing(DatedTrip::tripSelectionRef));
            return List.copyOf(result);
        });
    }

    /** Только селекторы; ссылка фиксирует ровно одну ревизию и дату, но не даёт разрешения. */
    public SelectedSegment select(UUID routeId,UUID directionId,LocalDate date,String tripSelectionRef,
                                  UUID boarding,UUID alighting) {
        List<Grant> grants=grants(Operation.SELECT,routeId,directionId,date);
        if(!id(boarding) || !id(alighting) || boarding.equals(alighting))
            throw denied();
        UUID revisionId=parseReference(tripSelectionRef);
        return inReadSnapshot(()-> {
            List<Candidate> found=new ArrayList<>();
            for(Grant grant:grants) found.addAll(candidates(grant,date,revisionId));
            if(found.size()!=1) throw denied();
            DatedTrip trip=load(found.get(0),date);
            if(!tripSelectionRef.equals(trip.tripSelectionRef())) throw denied();
            Occurrence board=null,alight=null;
            for(Occurrence o:trip.occurrences()) {
                if(boarding.equals(o.occurrenceId())) board=o;
                if(alighting.equals(o.occurrenceId())) alight=o;
            }
            if(board==null || alight==null || board.order()>=alight.order()
                    || !board.pickup() || !alight.dropoff()) throw denied();
            long distance=alight.cumulativeMeters()-board.cumulativeMeters();
            if(distance<=0) throw denied();
            Instant departure=instant(trip,board.departure()),arrival=instant(trip,alight.arrival());
            Assignment proof=assignment(trip,departure,arrival);
            return new SelectedSegment(trip,board,alight,distance,departure,arrival,proof);
        });
    }

    private <T> T inReadSnapshot(Supplier<T> read) {
        return readTransaction.execute(status-> {
            // Отказ при несовместимом менеджере или соединении вместо незаметного ослабления изоляции.
            if(!"repeatable read".equals(jdbc.queryForObject("SHOW transaction_isolation",String.class))
                    || !"on".equals(jdbc.queryForObject("SHOW transaction_read_only",String.class)))
                throw denied();
            return read.get();
        });
    }

    private List<Grant> grants(Operation operation,UUID route,UUID direction,LocalDate date) {
        if(!id(route) || !id(direction) || date==null) throw denied();
        ReaderScope s;
        try { s=authority.requireVerifiedReader(); }
        catch(RuntimeException unavailable) { throw denied(); }
        Instant now=clock.instant();
        if(s==null || !s.verified() || s.revoked() || s.validFrom()==null || s.validUntil()==null
                || !s.validFrom().isBefore(s.validUntil()) || now.isBefore(s.validFrom())
                || !now.isBefore(s.validUntil()) || s.operations()==null || !s.operations().contains(operation)
                || s.grants()==null || s.grants().isEmpty()) throw denied();
        for(Grant g:s.grants()) {
            if(g==null || !id(g.tenantId()) || !id(g.carrierId()) || !id(g.routeId()) || !id(g.directionId())
                    || g.sourceNamespace()==null || !g.sourceNamespace().matches("[A-Za-z0-9._-]{1,64}"))
                throw denied();
        }
        List<Grant> result=s.grants().stream().filter(g->route.equals(g.routeId()) && direction.equals(g.directionId())).toList();
        if(result.isEmpty()) throw denied();
        return result;
    }

    /** NOT EXISTS проверяет полный lineage без фильтров перевозчика, каталога, даты или состояния. */
    private List<Candidate> candidates(Grant grant,LocalDate date,UUID revisionId) {
        String sql="SELECT r.id,r.source_revision,r.schedule_key FROM suburban_schedule_revision r "+
            "JOIN route_pattern_version v ON v.id=r.pattern_version_id "+
            "JOIN route_pattern p ON p.id=v.pattern_id JOIN route_direction d ON d.id=p.direction_id "+
            "WHERE r.tenant_id=? AND r.source_namespace=? AND r.planned_carrier_id=? AND d.route_id=? AND d.id=? "+
            "AND r.state='PUBLISHED' AND r.valid_from<=? AND r.valid_until>? "+
            "AND NOT EXISTS (SELECT 1 FROM suburban_schedule_revision n WHERE n.tenant_id=r.tenant_id "+
            "AND n.source_namespace=r.source_namespace AND n.schedule_key=r.schedule_key AND n.source_revision>r.source_revision)";
        List<Object> args=new ArrayList<>(List.of(grant.tenantId(),grant.sourceNamespace(),grant.carrierId(),
            grant.routeId(),grant.directionId(),date,date));
        if(revisionId!=null) { sql+=" AND r.id=?"; args.add(revisionId); }
        return jdbc.query(sql,(rs,n)->new Candidate(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),grant),
            args.toArray());
    }

    private DatedTrip load(Candidate c,LocalDate date) {
        Grant g=c.grant();
        VerifiedRevision v=verifier.verifyPersisted(new DataScope(g.tenantId(),g.sourceNamespace(),g.carrierId()),
            c.key(),c.revisionId(),c.revision());
        var e=v.source();
        if(!"PUBLISHED".equals(e.state()) || date.isBefore(e.validFrom()) || !date.isBefore(e.validUntil())
                || !id(e.patternVersionId()) || !id(v.receipt().receiptId()) || !id(v.receipt().revisionId())) throw denied();
        List<Catalogue> rows=jdbc.query("SELECT d.route_id,d.id,p.id,v.effective_from,v.effective_until "+
            "FROM route_pattern_version v JOIN route_pattern p ON p.id=v.pattern_id "+
            "JOIN route_direction d ON d.id=p.direction_id WHERE v.id=?",
            (rs,n)->new Catalogue(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),
                new Window(toInstant(rs.getTimestamp(4)),toInstant(rs.getTimestamp(5)))),e.patternVersionId());
        if(rows.size()!=1) throw denied();
        Catalogue cat=rows.get(0);
        if(!g.routeId().equals(cat.routeId()) || !g.directionId().equals(cat.directionId()) || !id(cat.patternId())) throw denied();
        Scope scope=new Scope(e.claimedTenant(),e.claimedSource(),e.claimedCarrier(),cat.routeId(),cat.directionId(),
            cat.patternId(),e.patternVersionId());
        Publication publication=new Publication(e.sourceRevision(),v.receipt().revisionId(),v.receipt().receiptId(),
            v.digestProfile(),v.receipt().digest(),e.patternFingerprint());
        List<Occurrence> occurrences=new ArrayList<>();
        for(int i=0;i<v.catalog().size();i++) {
            var stop=v.catalog().get(i); var time=v.times().get(i);
            if(!id(stop.occurrenceId())) throw denied();
            occurrences.add(new Occurrence(stop.occurrenceId(),stop.sequence(),stop.pickup(),stop.dropoff(),
                stop.meters(),time.arrival(),time.departure()));
        }
        UUID tripId=ScheduleSnapshotVerifier.tripId(v.receipt().revisionId(),e.templateKey(),date);
        DatedTrip trip=new DatedTrip(scope,e.scheduleKey(),e.templateKey(),
            reference(scope,publication,e.scheduleKey(),e.templateKey(),date,tripId),tripId,publication,date,
            e.validFrom(),e.validUntil(),e.timezone(),cat.validity(),v.carrierEvidence(),occurrences);
        // Проверка однозначности всех времён, включая промежуточные остановки.
        Instant previous=null;
        for(Occurrence o:occurrences) {
            for(LocalTime local:new LocalTime[]{o.arrival(),o.departure()}) {
                if(local==null) continue;
                Instant current=instant(trip,local);
                if(previous!=null && current.isBefore(previous)) throw denied();
                previous=current;
            }
        }
        return trip;
    }

    private Assignment assignment(DatedTrip trip,Instant departure,Instant arrival) {
        if(!departure.isBefore(arrival) || !covers(trip.catalogueValidity(),departure,arrival)) throw denied();
        Scope s=trip.scope();
        List<Assignment> rows=jdbc.query("SELECT id,legal_entity_id,evidence_reference,valid_from,valid_until "+
            "FROM operator_assignment WHERE route_id=? AND legal_entity_id=? AND role='CARRIER' AND status='VERIFIED' "+
            "AND valid_from<=? AND (valid_until IS NULL OR valid_until>=?)",
            (rs,n)->new Assignment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),
                new Window(toInstant(rs.getTimestamp(4)),toInstant(rs.getTimestamp(5)))),
            s.routeId(),s.carrierId(),java.sql.Timestamp.from(departure),java.sql.Timestamp.from(arrival));
        if(rows.size()!=1) throw denied();
        Assignment a=rows.get(0);
        if(!id(a.id()) || !s.carrierId().equals(a.carrierId()) || a.evidenceRef()==null || a.evidenceRef().isBlank()
                || !a.evidenceRef().equals(trip.plannedCarrierEvidence()) || !covers(a.validity(),departure,arrival))
            throw denied();
        return a;
    }

    private static boolean covers(Window w,Instant departure,Instant arrival) {
        return w!=null && w.from()!=null && (w.until()==null || w.from().isBefore(w.until()))
            && !departure.isBefore(w.from()) && (w.until()==null || !arrival.isAfter(w.until()));
    }

    private static Instant instant(DatedTrip trip,LocalTime time) {
        if(time==null) throw denied();
        var local=trip.serviceDate().atTime(time);
        var offsets=ZoneId.of(trip.timezone()).getRules().getValidOffsets(local);
        if(offsets.size()!=1) throw denied();
        return local.toInstant(offsets.get(0));
    }

    private static Instant toInstant(java.sql.Timestamp t) { return t==null?null:t.toInstant(); }

    /** Версионированная непрозрачная ссылка; хеш связывает область, дату, ревизию и профиль. */
    private static String reference(Scope s,Publication p,String key,String template,LocalDate date,UUID tripId) {
        String material=String.join("|","QRP-SUB-REF-1",s.tenantId().toString(),s.sourceNamespace(),s.carrierId().toString(),
            s.routeId().toString(),s.directionId().toString(),s.patternId().toString(),s.patternVersionId().toString(),
            key,template,date.toString(),tripId.toString(),Long.toString(p.sourceRevision()),p.revisionId().toString(),
            p.receiptId().toString(),p.digestProfile(),p.sourceDigest(),p.catalogueFingerprint());
        try {
            return REF_PREFIX+p.revisionId()+"."+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException("Нет SHA-256",impossible); }
    }

    private static UUID parseReference(String ref) {
        if(ref==null || !ref.matches("QRP-SUB-REF-1\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.[0-9a-f]{64}"))
            throw denied();
        UUID id=UUID.fromString(ref.substring(REF_PREFIX.length(),REF_PREFIX.length()+36));
        if(!id(id)) throw denied();
        return id;
    }

    private static boolean id(UUID id) { return id!=null && !id.equals(new UUID(0,0)); }
    private static SecurityException denied() { return new SecurityException("Чтение расписания не разрешено"); }
}
