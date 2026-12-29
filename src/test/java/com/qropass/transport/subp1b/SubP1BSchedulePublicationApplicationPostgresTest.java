package com.qropass.transport.subp1b;

import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService;
import com.qropass.transport.schedulepublication.SchedulePublicationApplicationService.PublishedSchedule;
import com.qropass.transport.schedulepublication.TrustedScheduleAuthority;
import com.qropass.transport.service.TransportPublicationService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Instant;
import java.util.UUID;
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
        UUID direction=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID(),assignment=UUID.randomUUID();
        jdbc.update("INSERT INTO legal_entity(id,legal_name,status) VALUES(?,'SYNTHETIC CARRIER','ACTIVE')",carrier);
        jdbc.update("INSERT INTO legal_entity(id,legal_name,status) VALUES(?,'SYNTHETIC OTHER','ACTIVE')",otherCarrier);
        jdbc.update("INSERT INTO route(id,route_number) VALUES(?,'SUB-B02')",route);
        jdbc.update("INSERT INTO route_direction(id,route_id,direction_code) VALUES(?,?,'OUT')",direction,route);
        jdbc.update("INSERT INTO route_pattern(id,direction_id,pattern_code) VALUES(?,?,'MAIN')",pattern,direction);
        jdbc.update("INSERT INTO operator_assignment(id,route_id,legal_entity_id,role,status,valid_from,evidence_reference) " +
            "VALUES(?,?,?,'CARRIER','VERIFIED',?,'SYNTHETIC-EVIDENCE')",
            assignment,route,carrier,java.sql.Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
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
        assertThrows(SecurityException.class,()->service.select("schedule-01",DATE,boarding,alighting));
        assertEquals(3,count("suburban_schedule_revision"));
        assertEquals(3,count("suburban_schedule_receipt"));
        assertEquals(receipt.receiptId(),jdbc.queryForObject(
            "SELECT id FROM suburban_schedule_receipt WHERE revision_id=?",UUID.class,receipt.revisionId()));
        assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
            "UPDATE suburban_schedule_revision SET state='CANCELLED' WHERE id=?",receipt.revisionId()));
    }
}
