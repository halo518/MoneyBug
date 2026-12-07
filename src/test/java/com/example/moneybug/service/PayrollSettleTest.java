package com.example.moneybug.service;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 인건비 정산 확정·취소 규칙. */
class PayrollSettleTest {

    private final PayrollRepository payrolls = mock(PayrollRepository.class);
    private final StoreWorkerRepository workers = mock(StoreWorkerRepository.class);
    private final StoreAccess access = mock(StoreAccess.class);
    private final PayrollCalculator calc = mock(PayrollCalculator.class);
    private final PayrollSettlementRepository settlements = mock(PayrollSettlementRepository.class);
    private final StoreRepository stores = mock(StoreRepository.class);
    private final PayrollService service = new PayrollService(payrolls, workers, access, calc, settlements, stores);
    private final Store store = new Store();
    private final YearMonth lastMonth = YearMonth.from(TimeUtil.today()).minusMonths(1);

    private static StoreWorker sw(int id, StoreWorker.Status status) {
        StoreWorker w = new StoreWorker();
        w.setId(id);
        w.setStatus(status);
        return w;
    }

    /** minutes 600, base 100,000, 주휴 20,000, 가산 5,000, 공제 4,125. */
    private static PayslipDto.Response slip(int base) {
        int gross = base + 20000 + 5000;
        return new PayslipDto.Response(0, 0, 0, 600, base, 20000, 5000, gross, 4125, gross - 4125, false, 0,
                List.of());
    }

    @BeforeEach
    void setUp() {
        store.setId(35);
        when(access.requireOwner(1, 35)).thenReturn(store);
        when(access.requireOwner(2, 35)).thenThrow(ApiException.forbidden("사장님만 사용할 수 있어요"));
        when(stores.findByIdForUpdate(35)).thenReturn(Optional.of(store));
        when(payrolls.findByStoreWorkerStoreIdAndPayrollMonth(eq(35), any())).thenReturn(List.of());
    }

    @Test
    void 끝난_달은_서버_계산값을_직원별로_고정한다() {
        when(settlements.findByStoreIdAndMonth(35, lastMonth.toString())).thenReturn(Optional.empty());
        StoreWorker active = sw(73, StoreWorker.Status.ACTIVE);
        StoreWorker leftPaid = sw(74, StoreWorker.Status.LEFT);
        StoreWorker leftNone = sw(75, StoreWorker.Status.LEFT);
        when(workers.findByStoreIdAndStatusIn(eq(35), anyList())).thenReturn(List.of(active, leftPaid, leftNone));
        when(calc.calculate(eq(store), eq(active), eq(lastMonth), eq(false), any())).thenReturn(slip(100000));
        when(calc.calculate(eq(store), eq(leftPaid), eq(lastMonth), eq(false), any())).thenReturn(slip(50000));
        when(calc.calculate(eq(store), eq(leftNone), eq(lastMonth), eq(false), any()))
                .thenReturn(new PayslipDto.Response(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, 0, List.of()));

        StoreDetailDto.Settlement r = service.settle(1, 35, lastMonth);

        // 그 달 급여가 없는 퇴사자는 빠진다(인건비 화면과 같은 대상).
        assertEquals(List.of(73, 74), r.rows().stream().map(StoreDetailDto.SettledPay::staffId).toList());
        StoreDetailDto.SettledPay first = r.rows().get(0);
        assertEquals(new StoreDetailDto.SettledPay(73, 600, 100000, 20000, 5000, 4125), first);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Payroll>> saved = ArgumentCaptor.forClass(List.class);
        verify(payrolls).saveAll(saved.capture());
        Payroll p = saved.getValue().get(0);
        assertEquals(125000, p.getGrossPay());
        assertEquals(120875, p.getFinalSalary());
        assertEquals(lastMonth.toString(), p.getPayrollMonth());
        ArgumentCaptor<PayrollSettlement> s = ArgumentCaptor.forClass(PayrollSettlement.class);
        verify(settlements).save(s.capture());
        assertEquals(lastMonth.toString(), s.getValue().getMonth());
        assertEquals(store, s.getValue().getStore());
    }

    @Test
    void 이번_달과_다음_달은_확정할_수_없다() {
        YearMonth thisMonth = YearMonth.from(TimeUtil.today());
        for (YearMonth ym : List.of(thisMonth, thisMonth.plusMonths(1))) {
            ApiException e = assertThrows(ApiException.class, () -> service.settle(1, 35, ym));
            assertEquals("MONTH_NOT_OVER", e.getCode());
            assertEquals(400, e.getStatus().value());
        }
        verify(settlements, never()).save(any());
    }

    @Test
    void 이미_확정한_달은_409_이고_새로_저장하지_않는다() {
        when(settlements.findByStoreIdAndMonth(35, lastMonth.toString()))
                .thenReturn(Optional.of(new PayrollSettlement()));
        ApiException e = assertThrows(ApiException.class, () -> service.settle(1, 35, lastMonth));
        assertEquals("ALREADY_SETTLED", e.getCode());
        assertEquals(409, e.getStatus().value());
        // 잠금을 잡은 뒤 확인한다(동시 요청은 잠금에서 줄 선다).
        verify(stores).findByIdForUpdate(35);
        verify(payrolls, never()).saveAll(any());
        verify(settlements, never()).save(any());
    }

    @Test
    void 취소하면_확정과_고정_행을_지운다() {
        PayrollSettlement existing = new PayrollSettlement();
        List<Payroll> rows = List.of(new Payroll());
        when(settlements.findByStoreIdAndMonth(35, lastMonth.toString())).thenReturn(Optional.of(existing));
        when(payrolls.findByStoreWorkerStoreIdAndPayrollMonth(35, lastMonth.toString())).thenReturn(rows);

        service.unsettle(1, 35, lastMonth);

        verify(payrolls).deleteAll(rows);
        verify(settlements).delete(existing);
    }

    @Test
    void 확정이_없는_달을_취소하면_404() {
        when(settlements.findByStoreIdAndMonth(35, lastMonth.toString())).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class, () -> service.unsettle(1, 35, lastMonth));
        assertEquals(404, e.getStatus().value());
    }

    @Test
    void 사장님이_아니면_확정도_취소도_403() {
        assertEquals(403, assertThrows(ApiException.class, () -> service.settle(2, 35, lastMonth)).getStatus().value());
        assertEquals(403, assertThrows(ApiException.class, () -> service.unsettle(2, 35, lastMonth)).getStatus().value());
        verify(stores, never()).findByIdForUpdate(any());
    }
}
