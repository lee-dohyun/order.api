package com.dh.order.service;

/**
 * 다른 서비스에서 답을 받지 못해 판단하지 못한 상태(시간 초과·연결 실패·5xx). 503 으로 응답한다(gateway#410).
 *
 * <p>409 는 "서버가 판단한 거절"이라 화면이 다시 보내지 않는다. 시간 초과까지 409 로 주면 같은 요청을 한 번 더
 * 보내면 될 일을 고객이 결제 실패로 본다. 주문 생성은 멱등 키, 재고 차감은 주문 ID 로 멱등하므로 재시도는 안전하다.
 */
public class UpstreamUnavailableException extends OrderStateException {

    public UpstreamUnavailableException(String messageKey) {
        super(messageKey);
    }
}
