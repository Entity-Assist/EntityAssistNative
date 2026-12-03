package com.entityassist.nativeimage;

import com.entityassist.enumerations.Operand;
import com.entityassist.enumerations.OrderByType;
import io.smallrye.mutiny.Uni;
import org.hibernate.boot.MetadataSources;
import org.hibernate.bytecode.internal.none.BytecodeProviderImpl;
import org.hibernate.bytecode.spi.BytecodeProvider;
import org.hibernate.reactive.mutiny.Mutiny;
import org.hibernate.reactive.provider.ReactiveServiceRegistryBuilder;

import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;

final class PostgresSmoke {
    private PostgresSmoke() {}

    public record Observation(String label, LocalDate observed) {}

    static void run() {
        String id = "m" + UUID.randomUUID().toString().replace("-", "");
        var registry = new ReactiveServiceRegistryBuilder()
                .applySetting("jakarta.persistence.jdbc.url", requiredEnvironment("EA_POSTGRES_URL"))
                .applySetting("jakarta.persistence.jdbc.user", requiredEnvironment("EA_POSTGRES_USER"))
                .applySetting("jakarta.persistence.jdbc.password", requiredEnvironment("EA_POSTGRES_PASSWORD"))
                .applySetting("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
                .applySetting("hibernate.boot.allow_jdbc_metadata_access", false)
                .applySetting("jakarta.persistence.validation.mode", "none")
                .applySetting(org.hibernate.cfg.AccessorSettings.ACCESSOR_STRATEGY, "reflection")
                .addService(BytecodeProvider.class, new BytecodeProviderImpl())
                .build();

        try (var factory = new MetadataSources(registry)
                .addAnnotatedClass(SmokeRow.class)
                .buildMetadata()
                .buildSessionFactory()) {
            var reactive = factory.unwrap(Mutiny.SessionFactory.class);
            var rows = reactive.withTransaction((session, transaction) -> session.createNativeQuery("""
                            create temporary table entityassist_native_smoke (
                                id varchar(36) primary key, label varchar(80) not null, observed date
                            ) on commit drop
                            """)
                            .executeUpdate()
                            .chain(() -> session.createNativeQuery("""
                                    insert into entityassist_native_smoke (id, label, observed)
                                    values (:id, 'selected', date '2024-02-29'),
                                           ('z', 'selected', null), ('a', 'selected', null), ('y', 'excluded', null)
                                    """)
                                    .setParameter("id", id)
                                    .executeUpdate())
                            .chain(() -> {
                                var builder = new SmokeRow.Builder(factory.getCriteriaBuilder());
                                builder.setSession(session);
                                builder.setEntity(new SmokeRow());
                                var idAttribute = factory.getMetamodel().entity(SmokeRow.class).getSingularAttribute("id");
                                return builder.where("label", Operand.Equals, "selected")
                                        .orderBy(idAttribute, OrderByType.DESC)
                                        .setFirstResults(1).setMaxResults(1).getAll()
                                        .call(() -> session.createSelectionQuery(
                                                "select label, observed from SmokeRow where id = :id", Observation.class)
                                                .setParameter("id", id).getSingleResult()
                                                .invoke(dto -> {
                                                    if (!dto.equals(new Observation("selected", LocalDate.of(2024, 2, 29)))) {
                                                        throw new AssertionError("Converted DTO projection");
                                                    }
                                                }));
                            }))
                    .await()
                    .atMost(Duration.ofSeconds(30));

            if (rows.size() != 1 || !id.equals(rows.getFirst().getId())
                    || !LocalDate.of(2024, 2, 29).equals(rows.getFirst().observed())) {
                throw new IllegalStateException("EntityAssist returned an unexpected PostgreSQL row");
            }
            verifyTransactions(reactive);
        } finally {
            ReactiveServiceRegistryBuilder.destroy(registry);
        }
        System.out.println("EntityAssist PostgreSQL query passed");
    }

    private static void verifyTransactions(Mutiny.SessionFactory factory) {
        // A session following a failed transaction must be discarded. Use a unique
        // table so that a new session can independently inspect the committed state.
        String table = "ea_fixture_" + UUID.randomUUID().toString().replace("-", "");
        var timeout = Duration.ofSeconds(30);
        factory.withTransaction((session, tx) -> session.createNativeQuery(
                "create table " + table + " (id integer primary key)").executeUpdate()
                .chain(() -> session.createNativeQuery("insert into " + table + " values (1)").executeUpdate()))
                .await().atMost(timeout);
        try {
            var expected = new IllegalStateException("rollback fixture");
            try {
                factory.withTransaction((session, tx) -> session.createNativeQuery(
                        "insert into " + table + " values (2)").executeUpdate()
                        .chain(() -> Uni.createFrom().failure(expected))).await().atMost(timeout);
                throw new AssertionError("Transaction failure did not propagate");
            } catch (IllegalStateException failure) {
                if (failure != expected) throw failure;
            }
            var ids = factory.withSession(session -> session.createNativeQuery(
                    "select id from " + table + " order by id", Integer.class).getResultList()).await().atMost(timeout);
            if (!ids.equals(java.util.List.of(1))) throw new AssertionError("Commit or rollback failed");
        } finally {
            factory.withTransaction((session, tx) -> session.createNativeQuery("drop table " + table).executeUpdate())
                    .await().atMost(timeout);
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Set " + name + " before running --postgres");
        }
        return value;
    }
}
