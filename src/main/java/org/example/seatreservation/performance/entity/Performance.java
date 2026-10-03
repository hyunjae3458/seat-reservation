package org.example.seatreservation.performance.entity;

import jakarta.persistence.*;

/** performance 테이블의 공연 식별자와 이름을 저장한다. */
@Entity
@Table(name = "performance")
public class Performance {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, length = 200)
    private String name;

    /** JPA가 공연 행을 복원할 때 사용한다. */
    protected Performance() {}

    /** 공연 ID을 반환한다. */
    public Long getId() { return id; }

    /** 공연 이름을 반환한다. */
    public String getName() { return name; }

}
