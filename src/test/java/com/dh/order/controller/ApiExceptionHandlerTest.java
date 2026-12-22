package com.dh.order.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dh.order.config.Messages;
import com.dh.order.service.OrderStateException;
import com.dh.order.service.OutOfStockException;
import com.dh.order.service.UpstreamUnavailableException;

/** 화면은 503 만 다시 보내고 409 는 사유를 그대로 보여 준다. 그 구분이 여기서 정해진다(gateway#410). */
class ApiExceptionHandlerTest {

    @RestController
    static class Thrower {
        @PostMapping("/unavailable")
        void unavailable() {
            throw new UpstreamUnavailableException("order.inventoryUnavailable");
        }

        @PostMapping("/paid")
        void paid() {
            throw new OrderStateException("order.alreadyPaid", "1");
        }

        @PostMapping("/out-of-stock")
        void outOfStock() {
            throw new OutOfStockException();
        }
    }

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new Thrower())
            .setControllerAdvice(new ApiExceptionHandler(messages())).build();

    private static Messages messages() {
        Messages messages = mock(Messages.class);
        when(messages.get(anyString(), any(Object[].class))).thenReturn("msg");
        return messages;
    }

    @Test
    @DisplayName("다른 서비스가 답하지 못하면 503 - 다시 보내도 되는 실패다")
    void upstreamUnavailableIs503() throws Exception {
        mockMvc.perform(post("/unavailable")).andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("이미 결제됨·재고 부족은 409 - 다시 보내도 결과가 같은 거절이다")
    void decisionsStay409() throws Exception {
        mockMvc.perform(post("/paid")).andExpect(status().isConflict());
        mockMvc.perform(post("/out-of-stock")).andExpect(status().isConflict());
    }
}
