package com.example.moneybug.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 매장 한 달의 인건비 정산 확정. 직원별 금액은 그 달 Payroll 행에 고정해 둔다. 매장-월당 1건. */
@Entity
@Table(name = "payroll_settlement", uniqueConstraints = {
        @UniqueConstraint(name = "uk_payroll_settlement_store_month", columnNames = {"store_id", "month"})
})
@Getter
@Setter
@NoArgsConstructor
public class PayrollSettlement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payroll_settlement_id")
    private Integer id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "store_id", nullable = false)
    private Store store;

    // yyyy-MM
    @Column(nullable = false, length = 7)
    private String month;

    @Column(name = "confirmed_at", nullable = false)
    private LocalDateTime confirmedAt;
}
