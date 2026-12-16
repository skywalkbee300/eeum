package validation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.ssafy.eeum.domain.album.dto.AlbumRequestDTO;
import org.ssafy.eeum.domain.album.service.AlbumService;
import org.ssafy.eeum.domain.auth.entity.User;
import org.ssafy.eeum.domain.auth.repository.UserRepository;
import org.ssafy.eeum.domain.family.entity.Family;
import org.ssafy.eeum.domain.family.entity.Supporter;
import org.ssafy.eeum.domain.family.repository.FamilyRepository;
import org.ssafy.eeum.domain.family.repository.SupporterRepository;
import org.ssafy.eeum.domain.iot.controller.IotDeviceSyncController;
import org.ssafy.eeum.domain.iot.dto.IotSyncDto;
import org.ssafy.eeum.domain.iot.service.IotDeviceService;
import org.ssafy.eeum.domain.iot.service.IotSyncService;
import org.ssafy.eeum.global.auth.model.DeviceDetails;
import org.ssafy.eeum.global.error.exception.CustomException;
import org.ssafy.eeum.global.error.model.ErrorCode;
import org.ssafy.eeum.global.infra.mqtt.MqttService;
import org.ssafy.eeum.global.infra.redis.RedisService;
import org.ssafy.eeum.global.infra.s3.S3Service;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = AlbumSyncOrderingTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "EEUM_ALBUM_SYNC_TEST", matches = "true")
class AlbumSyncOrderingTest {
    @Configuration(proxyBeanMethods = false)
    @EntityScan("org.ssafy.eeum")
    @EnableJpaRepositories("org.ssafy.eeum")
    @EnableJpaAuditing
    @Import({AlbumService.class, IotSyncService.class})
    @ImportAutoConfiguration(JacksonAutoConfiguration.class)
    static class Config {}

    @Autowired AlbumService albums;
    @Autowired IotSyncService sync;
    @Autowired FamilyRepository families;
    @Autowired UserRepository users;
    @Autowired SupporterRepository supporters;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoBean MqttService mqtt;
    @MockitoBean RedisService redis;
    @MockitoBean S3Service s3;

    @BeforeEach
    void stubS3() {
        when(s3.getPresignedUrl(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void incrementingCursorDoesNotSkipAConcurrentSameFamilyWrite() throws Exception {
        boolean baseline = "before".equals(System.getenv("EEUM_VARIANT"));
        int family = family("shared");
        int otherFamily = family("independent");
        User user = users.save(User.builder().name("fixture").build());
        albums.addPhoto(family, user, photo("seed"));
        int cursor = read(family, 0).getLastLogId();
        var inserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> first = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        albums.addPhoto(family, user, photo("first"));
                        inserted.countDown();
                        await(release);
                    }));
            await(inserted);
            Future<?> second = pool.submit(() -> albums.addPhotos(family, user, List.of(photo("second"))));
            if (baseline) {
                second.get(10, TimeUnit.SECONDS);
            } else {
                awaitRowLock(second);
                pool.submit(() -> albums.addPhoto(otherFamily, user, photo("other"))).get(10, TimeUnit.SECONDS);
                assertThat(descriptions(read(otherFamily, 0))).containsExactly("other");
                assertThat(second.isDone()).isFalse();
            }
            IotSyncDto interim = read(family, cursor);
            if (baseline) {
                assertThat(descriptions(interim)).containsExactly("second");
                assertThat(interim.getLastLogId()).isGreaterThan(cursor);
            } else {
                assertThat(descriptions(interim)).isEmpty();
                assertThat(interim.getLastLogId()).isEqualTo(cursor);
            }
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            IotSyncDto next = read(family, interim.getLastLogId());
            if (baseline) {
                assertThat(descriptions(next)).isEmpty();
                assertThat(descriptions(read(family, cursor))).containsExactlyInAnyOrder("first", "second");
            } else {
                assertThat(descriptions(next)).containsExactlyInAnyOrder("first", "second");
                assertThat(descriptions(read(family, next.getLastLogId()))).isEmpty();
            }
            System.out.printf("%s: cursor=%d, interim=%s@%d, next=%s@%d%n",
                    baseline ? "before" : "after", cursor, descriptions(interim), interim.getLastLogId(),
                    descriptions(next), next.getLastLogId());
        } finally {
            release.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(25, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rollbackDoesNotLeavePhotoLogOrNotificationAndNextWriteCanCommit() {
        int family = family("rollback");
        User user = users.save(User.builder().name("fixture").build());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            albums.addPhoto(family, user, photo("discarded"));
            verifyNoInteractions(redis);
            status.setRollbackOnly();
        });
        verifyNoInteractions(redis);
        assertThat(jdbc.queryForObject("select count(*) from media_assets where group_id = ?",
                Integer.class, family)).isZero();
        assertThat(descriptions(read(family, 0))).isEmpty();
        assertThat(read(family, 0).getLastLogId()).isZero();
        albums.addPhoto(family, user, photo("kept"));
        assertThat(descriptions(read(family, 0))).containsExactly("kept");
    }

    @Test
    void cursorReturnsLatestEditThenDeletion() {
        var family = families.save(Family.builder().groupName("edits").build());
        User user = users.save(User.builder().name("fixture").build());
        supporters.save(Supporter.builder().family(family).user(user)
                .role(Supporter.Role.CAREGIVER).representativeFlag(true).build());
        albums.addPhoto(family.getId(), user, photo("original"));
        IotSyncDto initial = read(family.getId(), 0);
        int photoId = initial.getAdded().getFirst().getId();
        albums.updatePhoto(photoId, photo("edited"));
        IotSyncDto edited = read(family.getId(), initial.getLastLogId());
        assertThat(descriptions(edited)).containsExactly("edited");
        albums.deletePhoto(photoId, user.getId());
        IotSyncDto deleted = read(family.getId(), edited.getLastLogId());
        assertThat(deleted.getDeleted()).containsExactly(photoId);
        assertThat(descriptions(deleted)).isEmpty();
        assertThat(read(family.getId(), initial.getLastLogId()).getDeleted()).containsExactly(photoId);
    }

    @Test
    @DisabledIfEnvironmentVariable(named = "EEUM_VARIANT", matches = "before")
    void aWaitingUpdateDoesNotUseTheSnapshotOfAnAlreadyDeletedPhoto() throws Exception {
        var family = families.save(Family.builder().groupName("delete-race").build());
        User user = users.save(User.builder().name("fixture").build());
        supporters.save(Supporter.builder().family(family).user(user)
                .role(Supporter.Role.CAREGIVER).representativeFlag(true).build());
        albums.addPhoto(family.getId(), user, photo("original"));
        IotSyncDto initial = read(family.getId(), 0);
        int photoId = initial.getAdded().getFirst().getId();
        var deleted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> deletion = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        albums.deletePhoto(photoId, user.getId());
                        deleted.countDown();
                        await(release);
                    }));
            await(deleted);
            Future<?> update = pool.submit(() -> albums.updatePhoto(photoId, photo("too late")));
            awaitRowLock(update);
            release.countDown();
            deletion.get(10, TimeUnit.SECONDS);
            var failure = assertThrows(ExecutionException.class, () -> update.get(10, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(CustomException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.ENTITY_NOT_FOUND));
            IotSyncDto delta = read(family.getId(), initial.getLastLogId());
            assertThat(delta.getDeleted()).containsExactly(photoId);
            assertThat(delta.getAdded()).isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from media_logs where group_id = ?",
                    Integer.class, family.getId())).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(25, TimeUnit.SECONDS)).isTrue();
        }
    }

    private int family(String name) {
        return families.save(Family.builder().groupName(name).build()).getId();
    }

    private IotSyncDto read(int family, int cursor) {
        return new IotDeviceSyncController(mock(IotDeviceService.class), sync)
                .syncAlbumForIot(new DeviceDetails("fixture-device", family), cursor).getData();
    }

    private static AlbumRequestDTO photo(String name) {
        return AlbumRequestDTO.builder().storageUrl("album/" + name).description(name)
                .takenAt(LocalDate.of(2026, 1, 1)).build();
    }

    private static List<String> descriptions(IotSyncDto dto) {
        return dto.getAdded().stream().map(IotSyncDto.SyncItem::getDescription).toList();
    }

    private void awaitRowLock(Future<?> writer) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            if (writer.isDone()) {
                writer.get();
                throw new AssertionError("The second writer committed without waiting for the family row");
            }
            if (jdbc.queryForObject("select count(*) from performance_schema.data_lock_waits",
                    Integer.class) > 0) {
                return;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("No MySQL lock wait observed");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
