package com.thock.back.shared.payment.domain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PG에 보내는 주문 번호. 우리 주문 번호 뒤에 구분값을 붙인 "주문 번호-구분값" 형식이다.
 * 결제에 실패한 주문 번호를 PG가 다시 받아 준다는 보장이 없어서 결제창을 열 때마다 다른 번호를 쓴다.
 * PG가 돌려주는 번호로 우리 주문을 찾을 때는 구분값을 떼야 한다.
 */
public final class PgOrderNumber {

    // 앞부분은 market의 주문 번호 형식과 같다: ORDER-yyyyMMdd-16진수 12자리
    private static final Pattern WITH_SUFFIX = Pattern.compile("(ORDER-\\d{8}-[0-9A-F]{12})-.+");

    private PgOrderNumber() {
    }

    /** 구분값을 뗀 주문 번호를 돌려준다. 구분값이 없으면 그대로 돌려준다. */
    public static String toOrderNumber(String pgOrderNumber) {
        Matcher matcher = WITH_SUFFIX.matcher(pgOrderNumber);
        return matcher.matches() ? matcher.group(1) : pgOrderNumber;
    }
}
