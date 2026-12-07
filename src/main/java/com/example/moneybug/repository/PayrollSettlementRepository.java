package com.example.moneybug.repository;

import com.example.moneybug.entity.PayrollSettlement;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PayrollSettlementRepository extends JpaRepository<PayrollSettlement, Integer> {

    Optional<PayrollSettlement> findByStoreIdAndMonth(Integer storeId, String month);

    /** month 는 "yyyy-MM" 문자열이라 사전순 비교가 날짜순과 같다. */
    List<PayrollSettlement> findByStoreIdAndMonthGreaterThanEqualOrderByMonthAsc(Integer storeId, String month);
}
