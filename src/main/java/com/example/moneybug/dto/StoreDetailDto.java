package com.example.moneybug.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import com.example.moneybug.entity.Payroll;
import com.example.moneybug.entity.PayrollSettlement;
import com.example.moneybug.entity.Store;
import com.example.moneybug.entity.StorePart;
import com.example.moneybug.entity.StoreWorker;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 설계서 §3.2 StoreDto: 매장 + 파트(parts) + 월별 인건비 추이(monthlyTotals). */
public class StoreDetailDto {

    public record Response(
            Integer id,
            // JSON 이름은 FE models.dart Store 와 같게
            @JsonProperty("ownerPersonId") Integer employerId,
            @JsonProperty("name") String storeName,
            String address,
            String code,
            @JsonProperty("isSmall") boolean underFive,
            int openMin,
            int closeMin,
            int weekendOpenMin,
            int weekendCloseMin,
            Store.SizeMode sizeMode,
            boolean noticeRequiredDefault,
            boolean substitutePush,
            StoreWorker.TaxType defaultDeduction,
            LocalDateTime scheduleConfirmedAt,
            List<StorePartDto.Response> parts,
            /** "yyyy-MM" -> 확정된 월 인건비. 서버가 Payroll 을 집계해 채운다. */
            Map<String, Integer> monthlyTotals,
            /** "yyyy-MM" -> 인건비 정산 확정(지난달부터). 예전 FE 는 모르는 키라 무시한다. */
            Map<String, Settlement> settlements) {

        /** 사장님이 아닌 사람에게: 가입 코드와 월별 인건비 추이를 뺀다. */
        public Response withoutOwnerData() {
            return new Response(id, employerId, storeName, address, "", underFive, openMin, closeMin,
                    weekendOpenMin, weekendCloseMin, sizeMode, noticeRequiredDefault, substitutePush,
                    defaultDeduction, scheduleConfirmedAt, parts, Map.of(), Map.of());
        }

        /** underFive: 실제 적용값(AUTO 면 재직 인원으로 계산한 값). */
        public static Response from(Store s, List<StorePart> parts, Map<String, Integer> monthlyTotals,
                                    boolean underFive, Map<String, Settlement> settlements) {
            return new Response(
                    s.getId(),
                    s.getEmployer().getId(),
                    s.getStoreName(),
                    s.getAddress(),
                    s.getCode(),
                    underFive,
                    s.getOpenMin(),
                    s.getCloseMin(),
                    s.getWeekendOpenMin(),
                    s.getWeekendCloseMin(),
                    s.getSizeMode(),
                    s.isNoticeRequiredDefault(),
                    s.isSubstitutePush(),
                    s.getDefaultDeduction(),
                    s.getScheduleConfirmedAt(),
                    parts.stream().map(StorePartDto.Response::from).toList(),
                    monthlyTotals,
                    settlements);
        }
    }

    /** 인건비 정산 확정: 확정 시각 + 그때 고정한 직원별 금액. FE models.dart PayrollSettlement. */
    public record Settlement(LocalDateTime confirmedAt, List<SettledPay> rows) {
        public static Settlement of(PayrollSettlement s, List<Payroll> rows) {
            return new Settlement(s.getConfirmedAt(), rows.stream().map(SettledPay::of).toList());
        }
    }

    /** 직원 한 명의 확정 금액. gross = base + weeklyHoliday + premium, net = gross - deduction (FE 가 계산). */
    public record SettledPay(Integer staffId, int minutes, int base, int weeklyHoliday, int premium, int deduction) {
        static SettledPay of(Payroll p) {
            return new SettledPay(p.getStoreWorker().getId(), n(p.getTotalWorkTime()), n(p.getBasePay()),
                    n(p.getWeeklyHolidayAllowance()), n(p.getTotalOvertimeAllowance()), n(p.getDeductionAmount()));
        }

        private static int n(Integer v) {
            return v == null ? 0 : v;
        }
    }

    /** GET /stores/{id}/code */
    public record CodeResponse(String code) {}

    /** PUT /stores/{id}/parts/needs — store.parts 순서대로의 필요 인원(0~99). 개수는 파트 수와 같아야 한다. */
    public record PartNeedsRequest(@jakarta.validation.constraints.NotNull List<Integer> needs) {} // 원소 검사는 StoreService.applyNeeds(INVALID_NEED)

    /** POST /stores/join-requests 요청 */
    public record JoinRequest(@jakarta.validation.constraints.NotBlank String code) {}

    /** 가입 결과 (설계서 JoinResult) */
    public enum JoinResult {
        REQUESTED, ALREADY_MEMBER, ALREADY_PENDING, NOT_FOUND;

        @com.fasterxml.jackson.annotation.JsonValue
        public String json() { return com.example.moneybug.entity.EnumJson.camel(this); }
    }

    public record JoinStoreRef(Integer id, String name) {}

    public record JoinResponse(JoinResult result, JoinStoreRef store) {}
}
