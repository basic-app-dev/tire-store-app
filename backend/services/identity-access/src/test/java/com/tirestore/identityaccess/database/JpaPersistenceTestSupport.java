package com.tirestore.identityaccess.database;

import java.util.UUID;

import javax.sql.DataSource;

import com.tirestore.identityaccess.IdentityAccessApplication;
import com.tirestore.identityaccess.employee.Employee;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

abstract class JpaPersistenceTestSupport extends DatabaseTestSupport {

    protected ConfigurableApplicationContext context;
    protected EntityManager entityManager;
    protected JdbcTemplate jdbc;
    protected TransactionTemplate transaction;

    @BeforeAll
    void startJpaContext() {
        context = new SpringApplicationBuilder(IdentityAccessApplication.class)
                .web(WebApplicationType.NONE)
                .registerShutdownHook(false)
                .run(
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + RUNTIME_USER,
                        "--spring.datasource.password=" + RUNTIME_PASSWORD,
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.url=" + jdbcUrl(),
                        "--spring.flyway.user=" + MIGRATOR_USER,
                        "--spring.flyway.password=" + MIGRATOR_PASSWORD
                );
        entityManager = SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory.class));
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterAll
    void closeJpaContext() {
        if (context != null) {
            context.close();
        }
    }

    protected UUID persistEmployee(String issuer, String subject, String code) {
        Employee employee = new Employee(issuer, subject, UUID.randomUUID() + "@example.test",
                "Test", "Employee", null, code, null);
        transaction.executeWithoutResult(status -> entityManager.persist(employee));
        return employee.getId();
    }
}
