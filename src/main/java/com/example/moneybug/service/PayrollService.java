package com.example.moneybug.service;

import com.example.moneybug.dto.LaborCostDto;
import com.example.moneybug.dto.PayslipDto;
import com.example.moneybug.dto.StoreDetailDto;
import com.example.moneybug.entity.Payroll;
import com.example.moneybug.entity.PayrollSettlement;
import com.example.moneybug.entity.Store;
import com.example.moneybug.entity.StoreWorker;
import com.example.moneybug.repository.PayrollRepository;
import com.example.moneybug.repository.PayrollSettlementRepository;
import com.example.moneybug.repository.StoreRepository;
import com.example.moneybug.repository.StoreWorkerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 급여 · 인건비 (설계서 §4.10). 계산은 PayrollCalculator. */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class PayrollService {

    private final PayrollRepository payrollRepository;
    private final StoreWorkerRepository storeWorkerRepository;
    private final StoreAccess access;
    private final PayrollCalculator calculator;
    private final PayrollSettlementRepository settlementRepository;
    private final StoreRepository storeRepository;

    /** GET .../staff/{staffId}/payslips/{yyyy-MM}?projected= — 사장님, 본인. */
    public PayslipDto.Response payslip(Integer userId, Integer storeId, Integer staffId, YearMonth month,
                                       boolean projected) {
        Store store = access.store(storeId);
        StoreWorker sw = access.staff(storeId, staffId);
        if (!access.isOwner(store, userId) && !sw.getWorker().getId().equals(userId)) {
            throw ApiException.forbidden("사장님 또는 본인만 급여명세를 볼 수 있어요");
        }
        return calculator.calculate(store, sw, validMonth(month.getYear(), month.getMonthValue()), projected,
                TimeUtil.now());
    }

    /**
     * GET /labor-cost — status != PENDING 직원 전원의 gross 합. 지난 달(확정 조회)은 저장된 정산(Payroll)이 있는 직원은 그 값,
     * 없는 직원은 계산 값. (거절된 직원은 근무가 없으므로 제외)
     */
    public LaborCostDto.Response laborCost(Integer userId, Integer storeId, int year, int month, boolean projected) {
        Store store = access.requireOwner(userId, storeId);
        YearMonth ym = validMonth(year, month);
        List<LaborCostDto.ByStaff> byStaff = byStaff(store, ym, projected, TimeUtil.now());
        long total = byStaff.stream().mapToLong(LaborCostDto.ByStaff::gross).sum();
        return new LaborCostDto.Response(year, month, total, byStaff);
    }

    /** 연도 2000~2100, 월 1~12 만 받는다. */
    private static YearMonth validMonth(int year, int month) {
        if (year < 2000 || year > 2100 || month < 1 || month > 12) {
            throw ApiException.badRequest("INVALID_MONTH", "연·월이 올바르지 않아요");
        }
        return YearMonth.of(year, month);
    }

    /** 직원별 그 달 gross. /labor-cost·/trend 가 같은 규칙을 쓴다. */
    private List<LaborCostDto.ByStaff> byStaff(Store store, YearMonth ym, boolean projected, LocalDateTime now) {
        Map<Integer, Integer> stored = new LinkedHashMap<>();
        if (!projected && ym.isBefore(YearMonth.from(now))) {
            for (Payroll p : payrollRepository.findByStoreWorkerStoreIdAndPayrollMonth(store.getId(), ym.toString())) {
                stored.put(p.getStoreWorker().getId(), storedGross(p));
            }
        }
        List<LaborCostDto.ByStaff> byStaff = new ArrayList<>();
        for (StoreWorker sw : storeWorkerRepository.findByStoreIdAndStatusIn(store.getId(),
                List.of(StoreWorker.Status.ACTIVE, StoreWorker.Status.LEFT))) {
            Integer fixed = stored.remove(sw.getId());
            byStaff.add(new LaborCostDto.ByStaff(sw.getId(),
                    fixed != null ? fixed : calculator.calculate(store, sw, ym, projected, now).gross()));
        }
        stored.forEach((id, gross) -> byStaff.add(new LaborCostDto.ByStaff(id, gross))); // 대기 등 목록 밖 직원의 저장 행
        return byStaff;
    }

    /** 그 달 매장 인건비(확정 조회). /trend 와 같은 값. */
    public long monthTotal(Store store, YearMonth ym) {
        return byStaff(store, ym, false, TimeUtil.now()).stream().mapToLong(LaborCostDto.ByStaff::gross).sum();
    }

    /** GET /labor-cost/trend?months= — 지난달부터 거슬러 올라가는 월별 합계. /labor-cost 확정 조회와 같은 값. */
    public LaborCostDto.TrendResponse trend(Integer userId, Integer storeId, int months) {
        Store store = access.requireOwner(userId, storeId);
        if (months < 1 || months > 24) {
            throw ApiException.badRequest("INVALID_MONTHS", "months 는 1~24 사이여야 해요");
        }
        YearMonth current = YearMonth.from(TimeUtil.today());
        List<LaborCostDto.MonthTotal> items = new ArrayList<>();
        for (int i = months; i >= 1; i--) {
            YearMonth ym = current.minusMonths(i);
            items.add(new LaborCostDto.MonthTotal(ym.toString(), monthTotal(store, ym)));
        }
        return new LaborCostDto.TrendResponse(items);
    }

    /**
     * POST /payroll-settlements/{yyyy-MM} — 사장님. 끝난 달만. 그 시점 서버 계산 값(확정 조회)을 직원별 Payroll 행으로
     * 고정한다. 대상은 인건비 화면과 같다: 재직 직원 전원 + 그 달 급여가 있는 퇴사자.
     */
    @Transactional
    public StoreDetailDto.Settlement settle(Integer userId, Integer storeId, YearMonth month) {
        access.requireOwner(userId, storeId);
        YearMonth ym = validMonth(month.getYear(), month.getMonthValue());
        LocalDateTime now = TimeUtil.now();
        if (!ym.isBefore(YearMonth.from(now))) {
            throw ApiException.badRequest("MONTH_NOT_OVER",
                    "아직 끝나지 않은 달은 정산을 확정할 수 없어요. 다음 달 1일부터 확정해 주세요");
        }
        // 매장 행 잠금: 같은 달 동시 확정을 줄 세운다(뒤 요청은 아래에서 409). uk_payroll_settlement_store_month 가 마지막 방어.
        Store store = storeRepository.findByIdForUpdate(storeId)
                .orElseThrow(() -> ApiException.notFound("매장을 찾을 수 없어요"));
        if (settlementRepository.findByStoreIdAndMonth(storeId, ym.toString()).isPresent()) {
            throw ApiException.conflict("ALREADY_SETTLED", "이미 정산을 확정한 달이에요");
        }
        // 예전에 저장된 행이 있으면 지금 계산 값으로 바꾼다. 같은 (직원, 월) 유니크라 삽입 전에 지운다.
        payrollRepository.deleteAll(payrollRepository.findByStoreWorkerStoreIdAndPayrollMonth(storeId, ym.toString()));
        payrollRepository.flush();
        List<Payroll> rows = new ArrayList<>();
        for (StoreWorker sw : storeWorkerRepository.findByStoreIdAndStatusIn(storeId,
                List.of(StoreWorker.Status.ACTIVE, StoreWorker.Status.LEFT))) {
            PayslipDto.Response p = calculator.calculate(store, sw, ym, false, now);
            if (sw.getStatus() != StoreWorker.Status.ACTIVE && p.gross() == 0) continue;
            Payroll row = new Payroll();
            row.setStoreWorker(sw);
            row.setPayrollMonth(ym.toString());
            row.setTotalWorkTime(p.minutes());
            row.setBasePay(p.base());
            row.setWeeklyHolidayAllowance(p.weeklyHoliday());
            row.setTotalOvertimeAllowance(p.premium());
            row.setGrossPay(p.gross());
            row.setDeductionAmount(p.deduction());
            row.setFinalSalary(p.net());
            rows.add(row);
        }
        payrollRepository.saveAll(rows);
        PayrollSettlement settlement = new PayrollSettlement();
        settlement.setStore(store);
        settlement.setMonth(ym.toString());
        settlement.setConfirmedAt(now);
        settlementRepository.save(settlement);
        return StoreDetailDto.Settlement.of(settlement, rows);
    }

    /** DELETE /payroll-settlements/{yyyy-MM} — 사장님. 고정 값을 지워 다시 실시간 계산으로 돌아간다. */
    @Transactional
    public void unsettle(Integer userId, Integer storeId, YearMonth month) {
        access.requireOwner(userId, storeId);
        storeRepository.findByIdForUpdate(storeId);
        PayrollSettlement settlement = settlementRepository.findByStoreIdAndMonth(storeId, month.toString())
                .orElseThrow(() -> ApiException.notFound("확정된 정산이 없어요"));
        payrollRepository.deleteAll(payrollRepository.findByStoreWorkerStoreIdAndPayrollMonth(storeId, month.toString()));
        settlementRepository.delete(settlement);
    }

    /** 저장된 정산의 총액. gross_pay 가 비어 있으면(0) 실지급+공제. PayrollRepository.sumGrossByMonthBefore 와 같은 규칙. */
    static int storedGross(Payroll p) {
        if (p.getGrossPay() != null && p.getGrossPay() > 0) return p.getGrossPay();
        int deduction = p.getDeductionAmount() != null ? p.getDeductionAmount() : 0;
        return p.getFinalSalary() + deduction;
    }
}
