package com.thock.back.settlement.shared.slack;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class SlackNotifierTest {

    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> contentLength = new AtomicReference<>();
    private HttpServer server;
    private int responseStatus = 200;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/hook", exchange -> {
            contentLength.set(exchange.getRequestHeaders().getFirst("Content-Length"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(responseStatus, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("월 정산 실패 내용을 웹훅으로 보낸다")
    void sendsAlert() {
        notifier().notifyMonthlySettlementFailure(7L, "2026-12", 3, "DB 오류");

        assertThat(body.get()).startsWith("{\"text\":").contains("sellerId: 7", "targetYearMonth: 2026-12", "DB 오류");
        assertThat(contentLength.get()).isNotNull();
    }

    @Test
    @DisplayName("슬랙이 오류로 응답하거나 연결되지 않아도 예외를 던지지 않는다")
    void failureIsSwallowed() {
        responseStatus = 500;
        assertThatCode(() -> notifier().notifyMonthlySettlementFailure(7L, "2026-12", 3, null)).doesNotThrowAnyException();
        assertThat(body.get()).isNotNull();

        SlackNotifier notifier = notifier();
        server.stop(0);
        assertThatCode(() -> notifier.notifyMonthlySettlementFailure(7L, "2026-12", 3, null)).doesNotThrowAnyException();
    }

    private SlackNotifier notifier() {
        return new SlackNotifier("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
    }
}
