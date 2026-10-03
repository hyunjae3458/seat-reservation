package org.example.seatreservation.common.config;

import jakarta.persistence.EntityManagerFactory;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.JpaTransactionManager;

/** JPA 엔티티 변경과 PostgreSQL 전용 JDBC 문장을 같은 연결·트랜잭션에 참여시킨다. */
@Configuration
public class PersistenceConfiguration {
    /** 영속성 컨텍스트와 JDBC가 함께 커밋·롤백되도록 트랜잭션 관리자를 등록한다. */
    @Bean
    public JpaTransactionManager transactionManager(EntityManagerFactory entityManagerFactory, DataSource dataSource) {
        JpaTransactionManager jpaTransactionManager = new JpaTransactionManager(entityManagerFactory);
        jpaTransactionManager.setDataSource(dataSource);
        return jpaTransactionManager;
    }
}
