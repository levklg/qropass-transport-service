package com.qropass.transport.subp1b;

import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.PublishedSchedule;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.StopTime;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.SelectedTrip;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.Receipt;
import com.qropass.transport.schedulepublication.TrustedScheduleAuthority;
import com.qropass.transport.service.TransportPublicationService;
import java.nio.charset.StandardCharsets;
import com.qropass.transport.schedulepublication.ScheduleConsumerReadService;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.Grant;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.ReaderScope;
import com.qropass.transport.schedulepublication.TrustedScheduleReadAuthority.Operation;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.junit.jupiter.api.Assertions.*;

/** Один целевой application E2E c disposable PostgreSQL 15, только synthetic данные. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE)
class SubP1BSchedulePublicationApplicationPostgresTest {
    @Container static final PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:15");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) {
        props.add("spring.datasource.url",pg::getJdbcUrl);
        props.add("spring.datasource.username",pg::getUsername);
        props.add("spring.datasource.password",pg::getPassword);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired TransportPublicationService existingPublisher;

    private final UUID tenant=UUID.randomUUID(), otherTenant=UUID.randomUUID();
    private final UUID carrier=UUID.randomUUID(), otherCarrier=UUID.randomUUID();
    private final UUID route=UUID.randomUUID(), pattern=UUID.randomUUID(), version=UUID.randomUUID();
    private final UUID direction=UUID.randomUUID(), assignmentId=UUID.randomUUID();
    private UUID multiVersion;
    private String multiFingerprint;
    private List<StopTime> multiTimes;
    private final UUID boarding=UUID.randomUUID(), alighting=UUID.randomUUID();
    private static final String SOURCE="SYNTHETIC-TRANSCOM";
    private static final LocalDate DATE=LocalDate.of(2027,1,15);

    private SchedulePublicationApplicationService application(UUID verifiedTenant,UUID verifiedCarrier) {
        TrustedScheduleAuthority authority=() -> new TrustedScheduleAuthority.VerifiedScope(
            verifiedTenant,SOURCE,verifiedCarrier);
        return new SchedulePublicationApplicationService(jdbc,new TransactionTemplate(manager),existingPublisher,authority);
    }

    private PublishedSchedule schedule(String key,long revision,String state,String fingerprint,
                                       UUID claimedTenant,UUID claimedCarrier,UUID first) {
        PublishedSchedule unsigned=new PublishedSchedule(claimedTenant,SOURCE,claimedCarrier,key,revision,null,
            version,fingerprint,"directed-01",DATE.minusDays(1),DATE.plusDays(2),"Europe/Prague",
            state,first,alighting,LocalTime.of(8,0),LocalTime.of(8,12));
        return new PublishedSchedule(unsigned.claimedTenant(),unsigned.claimedSource(),
            unsigned.claimedCarrier(),unsigned.scheduleKey(),unsigned.sourceRevision(),
            SchedulePublicationApplicationService.digest(unsigned),unsigned.patternVersionId(),
            unsigned.patternFingerprint(),unsigned.templateKey(),unsigned.validFrom(),
            unsigned.validUntil(),unsigned.timezone(),unsigned.state(),unsigned.boardOccurrence(),
            unsigned.alightOccurrence(),unsigned.departure(),unsigned.arrival());
    }

    private void seedCatalog() {
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();
        jdbc.update("INSERT INTO legal_entity(id,legal_name,status) VALUES(?,'SYNTHETIC CARRIER','ACTIVE')",carrier);
        jdbc.update("INSERT INTO legal_entity(id,legal_name,status) VALUES(?,'SYNTHETIC OTHER','ACTIVE')",otherCarrier);
        jdbc.update("INSERT INTO route(id,route_number) VALUES(?,'SUB-B02')",route);
        jdbc.update("INSERT INTO route_direction(id,route_id,direction_code) VALUES(?,?,'OUT')",direction,route);
        jdbc.update("INSERT INTO route_pattern(id,direction_id,pattern_code) VALUES(?,?,'MAIN')",pattern,direction);
        jdbc.update("INSERT INTO operator_assignment(id,route_id,legal_entity_id,role,status,valid_from,evidence_reference) " +
            "VALUES(?,?,?,'CARRIER','VERIFIED',?,'SYNTHETIC-EVIDENCE')",
            assignmentId,route,carrier,java.sql.Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
        jdbc.update("INSERT INTO route_pattern_version(id,pattern_id,legal_entity_id,version_number,status,effective_from) " +
            "VALUES (?,?,?,1,'DRAFT',?)",version,pattern,carrier,
            java.sql.Timestamp.from(Instant.parse("2027-01-01T00:00:00Z")));
        jdbc.update("INSERT INTO stop(id,canonical_name) VALUES(?,'SYNTH-A')",a);
        jdbc.update("INSERT INTO stop(id,canonical_name) VALUES(?,'SYNTH-B')",b);
        jdbc.update("INSERT INTO stop_occurrence(id,pattern_version_id,stop_id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters) " +
            "VALUES(?,?,?,1,true,false,0)",boarding,version,a);
        jdbc.update("INSERT INTO stop_occurrence(id,pattern_version_id,stop_id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters) " +
            "VALUES(?,?,?,2,false,true,1500)",alighting,version,b);
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }

    @Test void b02ToB07TrustedApplicationAndImmutablePublication() throws Exception {
        assertLegacyDigest();
        seedCatalog();
        // Публикуем existing Transport Catalog Service, не повторяем его алгоритм в тесте.
        String fingerprint=existingPublisher.publish(version);
        SchedulePublicationApplicationService service=application(tenant,carrier);
        var first=schedule("schedule-01",1,"PUBLISHED",fingerprint,tenant,carrier,boarding);

        // B02: durable revision + stop times + receipt, вторая JDBC-visible проверка.
        var receipt=service.publish(first);
        assertNotNull(receipt.receiptId());
        assertEquals(1,count("suburban_schedule_revision"));
        assertEquals(2,count("suburban_schedule_stop"));
        assertEquals(1,count("suburban_schedule_receipt"));

        // B03: retry идемпотентен; stale/conflicting digest отвергнуты.
        assertEquals(receipt,service.publish(first));
        var newFormatUnsigned=new PublishedSchedule(tenant,SOURCE,carrier,first.scheduleKey(),1,null,
            version,fingerprint,first.templateKey(),first.validFrom(),first.validUntil(),first.timezone(),
            first.state(),List.of(new StopTime(boarding,null,first.departure()),
                new StopTime(alighting,first.arrival(),null)));
        var newFormat=new PublishedSchedule(tenant,SOURCE,carrier,first.scheduleKey(),1,
            SchedulePublicationApplicationService.digest(newFormatUnsigned),version,fingerprint,
            first.templateKey(),first.validFrom(),first.validUntil(),first.timezone(),first.state(),
            newFormatUnsigned.stopTimes());
        assertNotEquals(first.claimedDigest(),newFormat.claimedDigest());
        assertThrows(SecurityException.class,()->service.publish(newFormat));
        var altered=new PublishedSchedule(first.claimedTenant(),first.claimedSource(),first.claimedCarrier(),
            first.scheduleKey(),first.sourceRevision(),"sha256:"+"f".repeat(64),
            first.patternVersionId(),first.patternFingerprint(),first.templateKey(),first.validFrom(),
            first.validUntil(),first.timezone(),first.state(),first.boardOccurrence(),
            first.alightOccurrence(),first.departure(),first.arrival());
        assertThrows(SecurityException.class,()->service.publish(altered));
        assertThrows(SecurityException.class,()->service.publish(
            schedule("schedule-01",3,"PUBLISHED",fingerprint,tenant,carrier,boarding)));

        // B04: заявленный tenant/carrier и occurrence не переопределяют trusted scope.
        PublishedSchedule wrongSourceUnsigned=new PublishedSchedule(tenant,"OTHER-SOURCE",carrier,
            "schedule-01",2,null,version,fingerprint,"directed-01",DATE.minusDays(1),
            DATE.plusDays(2),"Europe/Prague","PUBLISHED",boarding,alighting,
            LocalTime.of(8,0),LocalTime.of(8,12));
        PublishedSchedule wrongSource=new PublishedSchedule(tenant,"OTHER-SOURCE",carrier,
            "schedule-01",2,SchedulePublicationApplicationService.digest(wrongSourceUnsigned),
            version,fingerprint,"directed-01",DATE.minusDays(1),DATE.plusDays(2),
            "Europe/Prague","PUBLISHED",boarding,alighting,LocalTime.of(8,0),LocalTime.of(8,12));
        assertThrows(SecurityException.class,()->service.publish(wrongSource));
        assertThrows(SecurityException.class,()->service.publish(
            schedule("schedule-01",2,"PUBLISHED",fingerprint,otherTenant,carrier,boarding)));
        assertThrows(SecurityException.class,()->service.publish(
            schedule("schedule-01",2,"PUBLISHED",fingerprint,tenant,otherCarrier,boarding)));
        assertThrows(SecurityException.class,()->service.publish(
            schedule("schedule-01",2,"PUBLISHED",fingerprint,tenant,carrier,UUID.randomUUID())));
        assertThrows(SecurityException.class,()->application(otherTenant,carrier).publish(first));
        assertThrows(SecurityException.class,()->application(tenant,otherCarrier).publish(first));
        assertThrows(SecurityException.class,()->service.publish(
            schedule("schedule-01",2,"PUBLISHED","sha256:"+"0".repeat(64),tenant,carrier,boarding)));
        assertThrows(SecurityException.class,()->new SchedulePublicationApplicationService(
            jdbc,new TransactionTemplate(manager),existingPublisher,()->null).publish(first));
        assertEquals(1,count("suburban_schedule_revision"));

        // B05: действительный application read, стабильная датированная identity.
        var trip=service.select("schedule-01",DATE,boarding,alighting);
        assertEquals(trip,service.select("schedule-01",DATE,boarding,alighting));
        assertEquals(receipt.receiptId(),trip.receiptId());
        assertEquals(carrier,trip.plannedCarrierId());
        assertEquals(fingerprint,trip.fingerprint());
        assertEquals("SYNTHETIC-EVIDENCE",trip.carrierEvidence());
        assertEquals(1500L,trip.distanceMeters());
        assertEquals("Europe/Prague",trip.timezone());
        assertEquals(LocalTime.of(8,12),trip.arrival());
        assertEquals(LocalTime.of(8,0),trip.departure());
        assertThrows(SecurityException.class,()->service.select("schedule-01",DATE,alighting,boarding));
        assertThrows(SecurityException.class,()->service.select("schedule-01",DATE,boarding,UUID.randomUUID()));
        assertThrows(SecurityException.class,()->service.select("schedule-01",DATE.plusDays(10),boarding,alighting));
        assertThrows(SecurityException.class,()->application(otherTenant,carrier)
            .select("schedule-01",DATE,boarding,alighting));

        // B04: принудительный отказ insert receipt доказывает rollback записанных revision/stop.
        String rollbackSql=new String(new ClassPathResource("subp1b/b02/rollback.sql")
            .getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        jdbc.execute(rollbackSql);
        assertThrows(RuntimeException.class,()->service.publish(
            schedule("rollback-only",1,"PUBLISHED",fingerprint,tenant,carrier,boarding)));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM suburban_schedule_revision WHERE schedule_key='rollback-only'",Integer.class));

        // B06: новое расписание — новая ревизия, старая квитанция не изменена; cancel скрывает рейс.
        var newer=service.publish(schedule("schedule-01",2,"PUBLISHED",fingerprint,tenant,carrier,boarding));
        assertNotEquals(receipt.receiptId(),newer.receiptId());
        assertNotEquals(trip.tripId(),service.select("schedule-01",DATE,boarding,alighting).tripId());
        assertThrows(SecurityException.class,()->service.publish(first));
        var cancelled=service.publish(schedule("schedule-01",3,"CANCELLED",fingerprint,tenant,carrier,boarding));
        assertNotEquals(newer.receiptId(),cancelled.receiptId());
        assertEquals(cancelled,service.publish(schedule("schedule-01",3,"CANCELLED",fingerprint,tenant,carrier,boarding)));
        assertThrows(SecurityException.class,()->service.select("schedule-01",DATE,boarding,alighting));
        assertEquals(3,count("suburban_schedule_revision"));
        assertEquals(3,count("suburban_schedule_receipt"));
        assertEquals(receipt.receiptId(),jdbc.queryForObject(
            "SELECT id FROM suburban_schedule_receipt WHERE revision_id=?",UUID.class,receipt.revisionId()));
        assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
            "UPDATE suburban_schedule_revision SET state='CANCELLED' WHERE id=?",receipt.revisionId()));
        multiStopScenario(service);
        persistedTwoStopScenarios(service,fingerprint);
        consumerScenarios(service,fingerprint);
    }

    private void assertLegacyDigest() {
        var fixed=new PublishedSchedule(UUID.fromString("00000000-0000-0000-0000-000000000001"),
            SOURCE,UUID.fromString("00000000-0000-0000-0000-000000000002"),"legacy",1,null,
            UUID.fromString("00000000-0000-0000-0000-000000000003"),"sha256:"+"0".repeat(64),
            "directed-01",DATE.minusDays(1),DATE.plusDays(2),"Europe/Prague","PUBLISHED",
            UUID.fromString("00000000-0000-0000-0000-000000000004"),
            UUID.fromString("00000000-0000-0000-0000-000000000005"),
            LocalTime.of(8,0),LocalTime.of(8,12));
        assertEquals("sha256:15e59708b6d8c635adddd3e7e397d06e06cddb7f84f47d06de2b8cced90db9fb",
            SchedulePublicationApplicationService.digest(fixed));
    }

    private UUID seedMultiCatalog(List<UUID> occurrences,boolean missingDistance) {
        UUID v=UUID.randomUUID();
        // Отдельная версия того же направленного pattern, не изменение опубликованной B-02.
        jdbc.update("INSERT INTO route_pattern_version(id,pattern_id,legal_entity_id,version_number,status,effective_from) " +
            "VALUES (?,?,?,?,'DRAFT',?)",v,pattern,carrier,missingDistance?3:2,
            java.sql.Timestamp.from(Instant.parse("2027-01-01T00:00:00Z")));
        long[] meters={0,3000,8500,12000};
        UUID repeatedStop=UUID.randomUUID();
        jdbc.update("INSERT INTO stop(id,canonical_name) VALUES(?,'SYNTH-LOOP')",repeatedStop);
        for(int i=0;i<occurrences.size();i++) {
            // A и C имеют общий stopId, но разные occurrence IDs и позиции.
            UUID stop=(i==0 || i==2)?repeatedStop:UUID.randomUUID();
            if(i==1 || i==3)
                jdbc.update("INSERT INTO stop(id,canonical_name) VALUES(?,'SYNTH-MULTI')",stop);
            jdbc.update("INSERT INTO stop_occurrence(id,pattern_version_id,stop_id,sequence_number,"+
                "pickup_allowed,dropoff_allowed,distance_meters) VALUES(?,?,?,?,?,?,?)",
                occurrences.get(i),v,stop,i+1,i<2,i>=2,missingDistance && i==2?null:meters[i]);
        }
        return v;
    }

    private PublishedSchedule multi(String key,long revision,String state,UUID v,String fp,List<StopTime> times) {
        var unsigned=new PublishedSchedule(tenant,SOURCE,carrier,key,revision,null,v,fp,"multi-01",
            DATE.minusDays(1),DATE.plusDays(2),"Europe/Prague",state,times);
        return new PublishedSchedule(tenant,SOURCE,carrier,key,revision,
            SchedulePublicationApplicationService.digest(unsigned),v,fp,"multi-01",
            DATE.minusDays(1),DATE.plusDays(2),"Europe/Prague",state,times);
    }

    private static void assertSegment(SelectedTrip trip,UUID from,UUID to,LocalTime departure,
                                      LocalTime arrival,long meters) {
        assertEquals(from,trip.boarding());
        assertEquals(to,trip.alighting());
        assertEquals(departure,trip.departure());
        assertEquals(arrival,trip.arrival());
        assertEquals(meters,trip.distanceMeters());
        assertEquals(DATE,trip.serviceDate());
        assertEquals("Europe/Prague",trip.timezone());
    }

    private void multiStopScenario(SchedulePublicationApplicationService service) {
        UUID a=UUID.randomUUID(),b=UUID.randomUUID(),c=UUID.randomUUID(),d=UUID.randomUUID();
        UUID v=seedMultiCatalog(List.of(a,b,c,d),false);
        String fp=existingPublisher.publish(v);
        List<StopTime> times=List.of(new StopTime(a,null,LocalTime.of(8,0)),
            new StopTime(b,LocalTime.of(8,5),LocalTime.of(8,6)),
            new StopTime(c,LocalTime.of(8,15),LocalTime.of(8,16)),
            new StopTime(d,LocalTime.of(8,23),null));
        multiVersion=v; multiFingerprint=fp; multiTimes=times;
        var first=multi("multi",1,"PUBLISHED",v,fp,times);
        long revisions=count("suburban_schedule_revision");
        long stops=count("suburban_schedule_stop");
        long receipts=count("suburban_schedule_receipt");

        // Полный ряд обязателен, включая вхождения с ограничениями посадки/высадки.
        var missing=List.of(times.get(0),times.get(1),times.get(3));
        var duplicate=List.of(times.get(0),times.get(1),
            new StopTime(b,LocalTime.of(8,15),LocalTime.of(8,16)),times.get(3));
        var foreign=List.of(times.get(0),times.get(1),
            new StopTime(boarding,LocalTime.of(8,15),LocalTime.of(8,16)),times.get(3));
        var unordered=List.of(times.get(0),times.get(2),times.get(1),times.get(3));
        var missingTime=List.of(times.get(0),new StopTime(b,null,LocalTime.of(8,6)),times.get(2),times.get(3));
        var reversedTime=List.of(times.get(0),new StopTime(b,LocalTime.of(8,5),LocalTime.of(8,4)),times.get(2),times.get(3));
        var reversedBetween=List.of(times.get(0),new StopTime(b,LocalTime.of(7,59),LocalTime.of(8,6)),times.get(2),times.get(3));
        for(var bad:List.of(missing,duplicate,foreign,unordered,missingTime,reversedTime,reversedBetween)) {
            var request=multi("multi",1,"PUBLISHED",v,fp,bad);
            assertNotEquals(first.claimedDigest(),request.claimedDigest());
            assertThrows(SecurityException.class,()->service.publish(request));
        }
        assertEquals(revisions,count("suburban_schedule_revision"));
        assertEquals(stops,count("suburban_schedule_stop"));
        assertEquals(receipts,count("suburban_schedule_receipt"));

        UUID incomplete=seedMultiCatalog(List.of(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID()),true);
        String incompleteFp=existingPublisher.publish(incomplete);
        List<UUID> incompleteIds=jdbc.query("SELECT id FROM stop_occurrence WHERE pattern_version_id=? ORDER BY sequence_number",
            (rs,n)->rs.getObject(1,UUID.class),incomplete);
        List<StopTime> incompleteTimes=new ArrayList<>();
        for(int i=0;i<times.size();i++)
            incompleteTimes.add(new StopTime(incompleteIds.get(i),times.get(i).arrival(),times.get(i).departure()));
        assertThrows(SecurityException.class,()->service.publish(
            multi("incomplete",1,"PUBLISHED",incomplete,incompleteFp,incompleteTimes)));
        assertEquals(revisions,count("suburban_schedule_revision"));

        var receipt=service.publish(first);
        assertEquals(receipt,service.publish(first));
        assertEquals(revisions+1,count("suburban_schedule_revision"));
        assertEquals(stops+4,count("suburban_schedule_stop"));
        assertEquals(receipts+1,count("suburban_schedule_receipt"));
        var changed=new ArrayList<>(times);
        changed.set(1,new StopTime(b,LocalTime.of(8,5),LocalTime.of(8,7)));
        var conflict=multi("multi",1,"PUBLISHED",v,fp,changed);
        assertNotEquals(first.claimedDigest(),conflict.claimedDigest());
        assertThrows(SecurityException.class,()->service.publish(conflict));
        assertThrows(SecurityException.class,()->service.publish(multi("multi",3,"PUBLISHED",v,fp,times)));
        assertThrows(SecurityException.class,()->application(otherTenant,carrier).publish(first));
        assertThrows(SecurityException.class,()->application(tenant,otherCarrier).publish(first));

        var ad=service.select("multi",DATE,a,d);
        var bc=service.select("multi",DATE,b,c);
        var bd=service.select("multi",DATE,b,d);
        assertSegment(ad,a,d,LocalTime.of(8,0),LocalTime.of(8,23),12000);
        assertSegment(service.select("multi",DATE,a,c),a,c,LocalTime.of(8,0),LocalTime.of(8,15),8500);
        assertSegment(bc,b,c,LocalTime.of(8,6),LocalTime.of(8,15),5500);
        assertSegment(bd,b,d,LocalTime.of(8,6),LocalTime.of(8,23),9000);
        assertNotEquals(ad,bd);
        assertNotEquals(bc,bd);
        for(var trip:List.of(ad,bc,bd)) {
            assertEquals(ad.tripId(),trip.tripId());
            assertEquals(receipt.revisionId(),trip.revisionId());
            assertEquals(receipt.receiptId(),trip.receiptId());
            assertEquals(v,trip.patternVersionId());
            assertEquals(fp,trip.fingerprint());
            assertEquals(carrier,trip.plannedCarrierId());
            assertEquals("SYNTHETIC-EVIDENCE",trip.carrierEvidence());
            assertEquals(first.claimedDigest(),trip.sourceDigest());
        }
        assertNotEquals(ad.tripId(),service.select("multi",DATE.plusDays(1),a,d).tripId());
        // C: высадка разрешена, посадка запрещена. B: посадка разрешена, высадка запрещена.
        for(var pair:List.of(List.of(d,a),List.of(b,b),List.of(boarding,d),List.of(a,UUID.randomUUID()),
                List.of(c,d),List.of(a,b))) {
            assertThrows(SecurityException.class,()->service.select("multi",DATE,pair.get(0),pair.get(1)));
        }
        assertThrows(SecurityException.class,()->service.select("multi",DATE.plusDays(2),a,d));
        assertThrows(SecurityException.class,()->application(otherTenant,carrier).select("multi",DATE,a,d));
        assertThrows(SecurityException.class,()->application(tenant,otherCarrier).select("multi",DATE,a,d));

        // Существующий B-02 trigger прерывает запись receipt после всех четырёх остановок.
        assertThrows(RuntimeException.class,()->service.publish(multi("rollback-only",1,"PUBLISHED",v,fp,times)));
        assertEquals(revisions+1,count("suburban_schedule_revision"));
        assertEquals(stops+4,count("suburban_schedule_stop"));
        assertEquals(receipts+1,count("suburban_schedule_receipt"));

        var revised=service.publish(multi("multi",2,"PUBLISHED",v,fp,changed));
        assertNotEquals(receipt.revisionId(),revised.revisionId());
        assertNotEquals(ad.tripId(),service.select("multi",DATE,a,d).tripId());
        assertEquals(LocalTime.of(8,7),service.select("multi",DATE,b,d).departure());
        assertThrows(SecurityException.class,()->service.publish(first));
        var cancellation=multi("multi",3,"CANCELLED",v,fp,changed);
        var cancelled=service.publish(cancellation);
        assertEquals(cancelled,service.publish(cancellation));
        assertThrows(SecurityException.class,()->service.select("multi",DATE,a,d));
        assertEquals(revisions+3,count("suburban_schedule_revision"));
        assertEquals(stops+12,count("suburban_schedule_stop"));
        assertEquals(receipts+3,count("suburban_schedule_receipt"));
        assertEquals(receipt.digest(),jdbc.queryForObject(
            "SELECT source_digest FROM suburban_schedule_receipt WHERE id=?",String.class,receipt.receiptId()));
        assertEquals(LocalTime.of(8,6),jdbc.queryForObject(
            "SELECT departure_time FROM suburban_schedule_stop WHERE revision_id=? AND occurrence_id=?",
            (rs,n)->rs.getObject(1,LocalTime.class),receipt.revisionId(),b));
        assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
            "UPDATE suburban_schedule_stop SET departure_time='09:00' WHERE revision_id=? AND occurrence_id=?",
            receipt.revisionId(),b));

        // Искусственный неполный снимок через JDBC: read не должен выбирать даже A→D.
        UUID partial=UUID.randomUUID();
        jdbc.update("INSERT INTO suburban_schedule_revision(id,tenant_id,source_namespace,schedule_key,"+
            "source_revision,source_digest,pattern_version_id,pattern_fingerprint,planned_carrier_id,"+
            "carrier_evidence_reference,template_key,valid_from,valid_until,timezone,state) "+
            "SELECT ?,tenant_id,source_namespace,'partial-read',1,source_digest,pattern_version_id,"+
            "pattern_fingerprint,planned_carrier_id,carrier_evidence_reference,template_key,valid_from,"+
            "valid_until,timezone,state FROM suburban_schedule_revision WHERE id=?",partial,receipt.revisionId());
        jdbc.update("INSERT INTO suburban_schedule_stop(revision_id,occurrence_id,sequence_number,arrival_time,departure_time) "+
            "SELECT ?,occurrence_id,sequence_number,arrival_time,departure_time FROM suburban_schedule_stop "+
            "WHERE revision_id=? AND occurrence_id<>?",partial,receipt.revisionId(),b);
        jdbc.update("INSERT INTO suburban_schedule_receipt(id,revision_id,source_digest) VALUES(?,?,?)",
            UUID.randomUUID(),partial,receipt.digest());
        assertThrows(SecurityException.class,()->service.select("partial-read",DATE,a,d));

        // B04-C03/C06: корректная старая ревизия не должна скрывать повреждённую последнюю.
        var good=multi("b04-multi-time",1,"PUBLISHED",v,fp,times);
        var original=service.publish(good);
        assertEquals(original,service.publish(good));
        assertSegment(service.select(good.scheduleKey(),DATE,a,d),a,d,LocalTime.of(8,0),LocalTime.of(8,23),12000);
        var latest=multi(good.scheduleKey(),2,"PUBLISHED",v,fp,times);
        // Изменено только промежуточное время, даже границы A→D от этого не меняются.
        var changedIntermediate=new ArrayList<>(times);
        changedIntermediate.set(1,new StopTime(b,LocalTime.of(8,5),LocalTime.of(8,7)));
        var control=multi("b04-multi-control",1,"PUBLISHED",v,fp,changedIntermediate);
        var controlReceipt=insertStored(control,changedIntermediate,control.templateKey(),control.claimedDigest(),null);
        assertEquals(controlReceipt,service.publish(control));
        assertSegment(service.select(control.scheduleKey(),DATE,b,c),b,c,LocalTime.of(8,7),LocalTime.of(8,15),5500);
        insertStored(latest,changedIntermediate,latest.templateKey(),latest.claimedDigest(),original.revisionId());
        assertStoredDenial(service,latest,a,d,"Сохранённое содержимое не соответствует единственному digest");
        assertStoredDenial(service,latest,b,c,"Сохранённое содержимое не соответствует единственному digest");
        assertEquals(original.digest(),jdbc.queryForObject(
            "SELECT source_digest FROM suburban_schedule_receipt WHERE id=?",String.class,original.receiptId()));
    }

    /** Синтетическая запись полного снимка без изменения триггеров/привилегий и без алгоритма digest в тесте. */
    private Receipt insertStored(PublishedSchedule request,List<StopTime> storedTimes,String storedTemplate,
                                 String receiptDigest,UUID predecessor) {
        UUID revisionId=UUID.randomUUID();
        jdbc.update("INSERT INTO suburban_schedule_revision(id,tenant_id,source_namespace,schedule_key,"+
            "source_revision,source_digest,pattern_version_id,pattern_fingerprint,planned_carrier_id,"+
            "carrier_evidence_reference,template_key,valid_from,valid_until,timezone,state,predecessor_id) "+
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            revisionId,request.claimedTenant(),request.claimedSource(),request.scheduleKey(),request.sourceRevision(),
            request.claimedDigest(),request.patternVersionId(),request.patternFingerprint(),request.claimedCarrier(),
            request.claimedCarrier().equals(otherCarrier)?"OTHER-EVIDENCE":"SYNTHETIC-EVIDENCE",storedTemplate,request.validFrom(),request.validUntil(),request.timezone(),
            request.state(),predecessor);
        for(int i=0;i<storedTimes.size();i++) {
            StopTime t=storedTimes.get(i);
            jdbc.update("INSERT INTO suburban_schedule_stop(revision_id,occurrence_id,sequence_number,arrival_time,departure_time) "+
                "VALUES(?,?,?,?,?)",revisionId,t.occurrenceId(),i+1,t.arrival(),t.departure());
        }
        UUID receiptId=null;
        if(receiptDigest!=null) {
            receiptId=UUID.randomUUID();
            jdbc.update("INSERT INTO suburban_schedule_receipt(id,revision_id,source_digest) VALUES(?,?,?)",
                receiptId,revisionId,receiptDigest);
        }
        return new Receipt(receiptId,revisionId,receiptDigest);
    }

    private List<Long> storedCounts() {
        return List.of(count("suburban_schedule_revision"),count("suburban_schedule_stop"),count("suburban_schedule_receipt"));
    }

    private void assertStoredDenial(SchedulePublicationApplicationService service,PublishedSchedule original,
                                    UUID from,UUID to,String expectedReason) {
        var before=storedCounts();
        // Запрос retry подписан штатным digest(e), отказ должен быть именно при проверке хранения.
        assertEquals(expectedReason,assertThrows(SecurityException.class,
            ()->service.select(original.scheduleKey(),DATE,from,to)).getMessage());
        assertEquals(before,storedCounts());
        assertEquals(expectedReason,assertThrows(SecurityException.class,
            ()->service.publish(original)).getMessage());
        assertEquals(before,storedCounts());
    }

    private void persistedTwoStopScenarios(SchedulePublicationApplicationService service,String fp) {
        List<StopTime> times=List.of(new StopTime(boarding,null,LocalTime.of(8,0)),
            new StopTime(alighting,LocalTime.of(8,12),null));

        // B04-C02: две остановки также могут иметь канонический формат B-03.
        var modern=multi("b04-modern-two",1,"PUBLISHED",version,fp,times);
        var modernReceipt=service.publish(modern);
        assertEquals(modernReceipt,service.publish(modern));
        var selected=service.select(modern.scheduleKey(),DATE,boarding,alighting);
        assertSegment(selected,boarding,alighting,LocalTime.of(8,0),LocalTime.of(8,12),1500);
        assertEquals(modernReceipt.receiptId(),selected.receiptId());
        assertEquals(modern.claimedDigest(),selected.sourceDigest());

        // B04-C03: полная legacy-форма, изменён только допустимый arrival.
        var legacy=schedule("b04-legacy-time",1,"PUBLISHED",fp,tenant,carrier,boarding);
        var changedTimes=List.of(times.get(0),new StopTime(alighting,LocalTime.of(8,13),null));
        insertStored(legacy,changedTimes,legacy.templateKey(),legacy.claimedDigest(),null);
        assertStoredDenial(service,legacy,boarding,alighting,"Сохранённое содержимое не соответствует единственному digest");

        // B04-C04: дата, scope, ключ и все времена допустимы, изменён один канонический header.
        var header=multi("b04-header",1,"PUBLISHED",version,fp,times);
        insertStored(header,times,"alternate-template",header.claimedDigest(),null);
        assertStoredDenial(service,header,boarding,alighting,"Сохранённое содержимое не соответствует единственному digest");

        // B04-C05: канонически верный полный ряд, но receipt отсутствует или digest receipt отличается.
        var missing=multi("b04-no-receipt",1,"PUBLISHED",version,fp,times);
        insertStored(missing,times,missing.templateKey(),null,null);
        assertStoredDenial(service,missing,boarding,alighting,"Квитанция не доказана");
        var wrong=multi("b04-receipt-mismatch",1,"PUBLISHED",version,fp,times);
        insertStored(wrong,times,wrong.templateKey(),modern.claimedDigest(),null);
        assertNotEquals(wrong.claimedDigest(),modern.claimedDigest());
        assertStoredDenial(service,wrong,boarding,alighting,"Квитанция не доказана");
    }

    private static final Instant READER_NOW=Instant.parse("2027-01-14T12:00:00Z");
    private static final Clock READER_CLOCK=Clock.fixed(READER_NOW,ZoneOffset.UTC);

    private ScheduleConsumerReadService reader(Set<Grant> grants,Set<Operation> operations) {
        return reader(()->new ReaderScope(true,false,READER_NOW.minusSeconds(60),READER_NOW.plusSeconds(60),operations,grants));
    }

    private ScheduleConsumerReadService reader(TrustedScheduleReadAuthority authority) {
        return new ScheduleConsumerReadService(jdbc,manager,authority,READER_CLOCK);
    }

    private ScheduleConsumerReadService.DatedTrip findTrip(ScheduleConsumerReadService reader,String key) {
        return reader.discover(route,direction,DATE).stream().filter(t->key.equals(t.scheduleKey())).findFirst().orElseThrow();
    }

    private void consumerScenarios(SchedulePublicationApplicationService publisher,String fp) {
        Grant main=new Grant(tenant,SOURCE,carrier,route,direction);
        Set<Operation> both=Set.of(Operation.DISCOVER,Operation.SELECT);
        ScheduleConsumerReadService reader=reader(Set.of(main),both);
        UUID a=multiTimes.get(0).occurrenceId(),b=multiTimes.get(1).occurrenceId();
        UUID c=multiTimes.get(2).occurrenceId(),d=multiTimes.get(3).occurrenceId();
        var original=multi("b05-discovery",1,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        var receipt=publisher.publish(original);
        var oldTrip=publisher.select(original.scheduleKey(),DATE,a,d);
        var legacy=schedule("b05-legacy",1,"PUBLISHED",fp,tenant,carrier,boarding);
        publisher.publish(legacy);

        // Независимое чтение не вызывает запрещающую authority издателя.
        AtomicInteger publisherCalls=new AtomicInteger();
        var forbiddenPublisher=new SchedulePublicationApplicationService(jdbc,new TransactionTemplate(manager),
            existingPublisher,()->{ publisherCalls.incrementAndGet(); throw new SecurityException("Издатель запрещён"); });
        assertThrows(SecurityException.class,()->forbiddenPublisher.select(original.scheduleKey(),DATE,a,d));
        var before=storedCounts();
        var found=findTrip(reader,original.scheduleKey());
        assertEquals(1,publisherCalls.get());
        assertEquals(found,findTrip(reader,original.scheduleKey()));
        // Даже внутри обычной транзакции чтение обязано открыть собственный проверенный snapshot.
        assertEquals(found,new TransactionTemplate(manager).execute(status->findTrip(reader,original.scheduleKey())));
        assertEquals(oldTrip.tripId(),found.tripId());
        assertEquals(receipt.receiptId(),found.publication().receiptId());
        assertEquals(receipt.digest(),found.publication().sourceDigest());
        assertEquals("QRP-SUB-P1-B03-1",found.publication().digestProfile());
        assertEquals(List.of(a,b,c,d),found.occurrences().stream().map(ScheduleConsumerReadService.Occurrence::occurrenceId).toList());
        assertEquals(List.of(0L,3000L,8500L,12000L),found.occurrences().stream().map(ScheduleConsumerReadService.Occurrence::cumulativeMeters).toList());
        var ad=reader.select(route,direction,DATE,found.tripSelectionRef(),a,d);
        var bc=reader.select(route,direction,DATE,found.tripSelectionRef(),b,c);
        assertEquals(12000L,ad.distanceMeters()); assertEquals(5500L,bc.distanceMeters());
        assertEquals(1,ad.boarding().order()); assertEquals(4,ad.alighting().order());
        assertEquals(2,bc.boarding().order()); assertEquals(3,bc.alighting().order());
        assertEquals(LocalTime.of(8,6),bc.boarding().departure());
        assertEquals(LocalTime.of(8,15),bc.alighting().arrival());
        assertEquals(found,bc.trip()); assertNotEquals(ad,bc);
        assertEquals(route,found.scope().routeId()); assertEquals(direction,found.scope().directionId());
        assertEquals(pattern,found.scope().patternId()); assertEquals(multiVersion,found.scope().patternVersionId());
        assertEquals(tenant,found.scope().tenantId()); assertEquals(SOURCE,found.scope().sourceNamespace());
        assertEquals(carrier,found.scope().carrierId());
        assertEquals(assignmentId,ad.assignment().id()); assertEquals("SYNTHETIC-EVIDENCE",ad.assignment().evidenceRef());
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"),ad.assignment().validity().from());
        assertNull(ad.assignment().validity().until()); assertNull(found.catalogueValidity().until());
        assertEquals("QRP-SUB-P1-B02-1",findTrip(reader,legacy.scheduleKey()).publication().digestProfile());
        var modernTwo=findTrip(reader,"b04-modern-two");
        assertEquals("QRP-SUB-P1-B03-1",modernTwo.publication().digestProfile());
        assertEquals(1500L,reader.select(route,direction,DATE,modernTwo.tripSelectionRef(),boarding,alighting).distanceMeters());
        var discovery=reader.discover(route,direction,DATE);
        assertEquals(discovery,reader.discover(route,direction,DATE));
        assertTrue(discovery.stream().noneMatch(t->Set.of("multi","schedule-01","partial-read","b04-multi-time",
            "b04-legacy-time","b04-header","b04-no-receipt","b04-receipt-mismatch").contains(t.scheduleKey())));
        assertTrue(reader.discover(route,direction,DATE.plusDays(2)).isEmpty());
        assertEquals(before,storedCounts());

        // Отдельные полномочия, отсутствие разрешения на операцию и исключение провайдера.
        for(var denied:List.of(reader(()->null),reader(()->{throw new IllegalStateException("Нет authority");}),
                reader(()->new ReaderScope(false,false,READER_NOW.minusSeconds(1),READER_NOW.plusSeconds(1),both,Set.of(main))),
                reader(()->new ReaderScope(true,true,READER_NOW.minusSeconds(1),READER_NOW.plusSeconds(1),both,Set.of(main))),
                reader(()->new ReaderScope(true,false,READER_NOW.minusSeconds(2),READER_NOW,both,Set.of(main))),
                reader(()->new ReaderScope(true,false,READER_NOW.plusSeconds(1),READER_NOW.plusSeconds(2),both,Set.of(main))),
                reader(Set.of(),both),reader(Set.of(new Grant(tenant,"*",carrier,route,direction)),both))) {
            assertThrows(SecurityException.class,()->denied.discover(route,direction,DATE));
            assertThrows(SecurityException.class,()->denied.select(route,direction,DATE,found.tripSelectionRef(),a,d));
        }
        assertThrows(SecurityException.class,()->reader(Set.of(main),Set.of(Operation.SELECT)).discover(route,direction,DATE));
        assertThrows(SecurityException.class,()->reader(Set.of(main),Set.of(Operation.DISCOVER)).select(route,direction,DATE,found.tripSelectionRef(),a,d));
        for(Grant inaccessible:List.of(new Grant(otherTenant,SOURCE,carrier,route,direction),
                new Grant(tenant,"OTHER-SOURCE",carrier,route,direction),
                new Grant(tenant,SOURCE,otherCarrier,route,direction))) {
            var restricted=reader(Set.of(inaccessible),both);
            assertTrue(restricted.discover(route,direction,DATE).isEmpty());
            assertThrows(SecurityException.class,()->restricted.select(route,direction,DATE,found.tripSelectionRef(),a,d));
        }
        assertThrows(SecurityException.class,()->reader.discover(UUID.randomUUID(),direction,DATE));
        assertThrows(SecurityException.class,()->reader.discover(route,UUID.randomUUID(),DATE));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE.plusDays(1),found.tripSelectionRef(),a,d));
        assertThrows(SecurityException.class,()->reader.select(route,UUID.randomUUID(),DATE,found.tripSelectionRef(),a,d));
        assertThrows(SecurityException.class,()->reader.select(UUID.randomUUID(),direction,DATE,found.tripSelectionRef(),a,d));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,"invalid-ref",a,d));
        for(var pair:List.of(List.of(d,a),List.of(a,a),List.of(c,d),List.of(a,b),List.of(boarding,d)))
            assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,found.tripSelectionRef(),pair.get(0),pair.get(1)));
        assertEquals(before,storedCounts());
        assertEquals(1,publisherCalls.get());

        // Новая ревизия заменяет ссылку, отмена не открывает старую ревизию.
        var next=multi(original.scheduleKey(),2,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        publisher.publish(next);
        var latest=findTrip(reader,original.scheduleKey());
        assertNotEquals(found.tripSelectionRef(),latest.tripSelectionRef());
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,found.tripSelectionRef(),a,d));
        publisher.publish(multi(original.scheduleKey(),3,"CANCELLED",multiVersion,multiFingerprint,multiTimes));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,latest.tripSelectionRef(),a,d));
        assertTrue(reader.discover(route,direction,DATE).stream().noneMatch(t->original.scheduleKey().equals(t.scheduleKey())));

        // Новая ревизия вне выбранной даты не возвращает предыдущую подходящую.
        var dated=multi("b05-shift-date",1,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        var datedReceipt=publisher.publish(dated);
        var datedTrip=findTrip(reader,dated.scheduleKey());
        var shiftedUnsigned=new PublishedSchedule(tenant,SOURCE,carrier,dated.scheduleKey(),2,null,multiVersion,multiFingerprint,
            dated.templateKey(),DATE.plusDays(3),DATE.plusDays(5),dated.timezone(),dated.state(),multiTimes);
        var shifted=new PublishedSchedule(tenant,SOURCE,carrier,dated.scheduleKey(),2,
            SchedulePublicationApplicationService.digest(shiftedUnsigned),multiVersion,multiFingerprint,dated.templateKey(),
            shiftedUnsigned.validFrom(),shiftedUnsigned.validUntil(),dated.timezone(),dated.state(),multiTimes);
        insertStored(shifted,multiTimes,shifted.templateKey(),shifted.claimedDigest(),datedReceipt.revisionId());
        assertTrue(reader.discover(route,direction,DATE).stream().noneMatch(t->dated.scheduleKey().equals(t.scheduleKey())));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,datedTrip.tripSelectionRef(),a,d));

        // Полная повреждённая latest: прежний исправный ref недействителен, новый ref-подстановка также отклоняется verifier.
        var good=multi("b05-corrupt",1,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        var goodReceipt=publisher.publish(good);
        var goodTrip=findTrip(reader,good.scheduleKey());
        var bad=multi(good.scheduleKey(),2,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        var changed=new ArrayList<>(multiTimes);
        changed.set(1,new StopTime(b,LocalTime.of(8,5),LocalTime.of(8,7)));
        var badReceipt=insertStored(bad,changed,bad.templateKey(),bad.claimedDigest(),goodReceipt.revisionId());
        assertTrue(reader.discover(route,direction,DATE).stream().noneMatch(t->good.scheduleKey().equals(t.scheduleKey())));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,goodTrip.tripSelectionRef(),a,d));
        String badRef=goodTrip.tripSelectionRef().replace(goodReceipt.revisionId().toString(),badReceipt.revisionId().toString());
        assertEquals("Сохранённое содержимое не соответствует единственному digest",assertThrows(SecurityException.class,
            ()->reader.select(route,direction,DATE,badRef,a,d)).getMessage());
        assertStoredDenial(publisher,bad,a,d,"Сохранённое содержимое не соответствует единственному digest");

        // Другой перевозчик на том же route/direction разрешён существующей моделью V1/V2.
        UUID otherVersion=UUID.randomUUID(),otherA=UUID.randomUUID(),otherD=UUID.randomUUID(),otherAssignment=UUID.randomUUID();
        UUID stopA=UUID.randomUUID(),stopD=UUID.randomUUID();
        jdbc.update("INSERT INTO operator_assignment(id,route_id,legal_entity_id,role,status,valid_from,evidence_reference) "+
            "VALUES(?,?,?,'CARRIER','VERIFIED',?,'OTHER-EVIDENCE')",otherAssignment,route,otherCarrier,
            java.sql.Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
        Instant otherEnd=Instant.parse("2027-01-17T00:00:00Z");
        jdbc.update("INSERT INTO route_pattern_version(id,pattern_id,legal_entity_id,version_number,status,effective_from,effective_until) "+
            "VALUES(?,?,?,4,'DRAFT',?,?)",otherVersion,pattern,otherCarrier,java.sql.Timestamp.from(Instant.parse("2027-01-01T00:00:00Z")),
            java.sql.Timestamp.from(otherEnd));
        jdbc.update("INSERT INTO stop(id,canonical_name) VALUES(?,'OTHER-A'),(?,'OTHER-D')",stopA,stopD);
        jdbc.update("INSERT INTO stop_occurrence(id,pattern_version_id,stop_id,sequence_number,pickup_allowed,dropoff_allowed,distance_meters) "+
            "VALUES(?,?,?,1,true,false,0),(?,?,?,2,false,true,4000)",otherA,otherVersion,stopA,otherD,otherVersion,stopD);
        String otherFp=existingPublisher.publish(otherVersion);
        var otherTimes=List.of(new StopTime(otherA,null,LocalTime.of(8,0)),new StopTime(otherD,LocalTime.of(8,12),null));
        var unsigned=new PublishedSchedule(tenant,SOURCE,otherCarrier,"b05-other",1,null,otherVersion,otherFp,"other-01",
            DATE.minusDays(1),DATE.plusDays(2),"Europe/Prague","PUBLISHED",otherTimes);
        var otherRequest=new PublishedSchedule(tenant,SOURCE,otherCarrier,unsigned.scheduleKey(),1,
            SchedulePublicationApplicationService.digest(unsigned),otherVersion,otherFp,"other-01",
            unsigned.validFrom(),unsigned.validUntil(),unsigned.timezone(),unsigned.state(),otherTimes);
        application(tenant,otherCarrier).publish(otherRequest);
        var all=reader(Set.of(main,new Grant(tenant,SOURCE,otherCarrier,route,direction)),both);
        var other=findTrip(all,otherRequest.scheduleKey());
        assertTrue(all.discover(route,direction,DATE).stream().anyMatch(t->carrier.equals(t.scope().carrierId())));
        assertEquals(otherCarrier,other.scope().carrierId());
        assertEquals(otherEnd,other.catalogueValidity().until());
        // Полный корректный digest, но дата рейса за пределами действующей версии каталога.
        var outUnsigned=new PublishedSchedule(tenant,SOURCE,otherCarrier,"b05-catalogue-out",1,null,otherVersion,otherFp,"other-01",
            DATE.plusDays(3),DATE.plusDays(5),"Europe/Prague","PUBLISHED",otherTimes);
        var out=new PublishedSchedule(tenant,SOURCE,otherCarrier,outUnsigned.scheduleKey(),1,
            SchedulePublicationApplicationService.digest(outUnsigned),otherVersion,otherFp,"other-01",
            outUnsigned.validFrom(),outUnsigned.validUntil(),outUnsigned.timezone(),outUnsigned.state(),otherTimes);
        insertStored(out,otherTimes,out.templateKey(),out.claimedDigest(),null);
        assertTrue(all.discover(route,direction,DATE.plusDays(3)).stream().noneMatch(t->out.scheduleKey().equals(t.scheduleKey())));
        assertEquals(otherAssignment,all.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD).assignment().id());
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD));

        // Синтетическая latest с иной областью перевозчика: не возвращать прежний разрешённый ряд.
        var carrierOld=multi("b05-forbidden-latest",1,"PUBLISHED",multiVersion,multiFingerprint,multiTimes);
        var carrierOldReceipt=publisher.publish(carrierOld);
        var carrierOldTrip=findTrip(reader,carrierOld.scheduleKey());
        var forbiddenUnsigned=new PublishedSchedule(tenant,SOURCE,otherCarrier,carrierOld.scheduleKey(),2,null,
            otherVersion,otherFp,"other-01",otherRequest.validFrom(),otherRequest.validUntil(),
            otherRequest.timezone(),otherRequest.state(),otherTimes);
        var forbiddenLatest=new PublishedSchedule(tenant,SOURCE,otherCarrier,carrierOld.scheduleKey(),2,
            SchedulePublicationApplicationService.digest(forbiddenUnsigned),otherVersion,otherFp,"other-01",
            forbiddenUnsigned.validFrom(),forbiddenUnsigned.validUntil(),forbiddenUnsigned.timezone(),forbiddenUnsigned.state(),otherTimes);
        insertStored(forbiddenLatest,otherTimes,forbiddenLatest.templateKey(),forbiddenLatest.claimedDigest(),carrierOldReceipt.revisionId());
        assertEquals(otherCarrier,findTrip(all,carrierOld.scheduleKey()).scope().carrierId());
        assertTrue(reader.discover(route,direction,DATE).stream().noneMatch(t->carrierOld.scheduleKey().equals(t.scheduleKey())));
        assertThrows(SecurityException.class,()->reader.select(route,direction,DATE,carrierOldTrip.tripSelectionRef(),a,d));

        // Актуальное назначение: несовпадающее доказательство, отсутствие и неоднозначность.
        jdbc.update("UPDATE operator_assignment SET evidence_reference='WRONG' WHERE id=?",otherAssignment);
        assertThrows(SecurityException.class,()->all.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD));
        jdbc.update("UPDATE operator_assignment SET evidence_reference='OTHER-EVIDENCE',status='DRAFT' WHERE id=?",otherAssignment);
        assertThrows(SecurityException.class,()->all.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD));
        jdbc.update("UPDATE operator_assignment SET status='VERIFIED',valid_until=? WHERE id=?",
            java.sql.Timestamp.from(Instant.parse("2027-01-14T00:00:00Z")),otherAssignment);
        assertThrows(SecurityException.class,()->all.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD));
        jdbc.update("UPDATE operator_assignment SET valid_until=NULL WHERE id=?",otherAssignment);
        jdbc.update("INSERT INTO operator_assignment(id,route_id,legal_entity_id,role,status,valid_from,evidence_reference) "+
            "VALUES(?,?,?,'CARRIER','VERIFIED',?,'OTHER-EVIDENCE')",UUID.randomUUID(),route,otherCarrier,
            java.sql.Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
        assertThrows(SecurityException.class,()->all.select(route,direction,DATE,other.tripSelectionRef(),otherA,otherD));
        assertTrue(all.discover(route,direction,DATE).stream().noneMatch(t->otherCarrier.equals(t.scope().carrierId())));
    }

}
