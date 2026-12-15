package com.example.usedlion.config;

import com.example.usedlion.service.ChatServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfigure implements WebSocketConfigurer {
    private final ChatServiceImpl chatService;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(chatService, "/ws/chat/{post_id}")
                .setAllowedOriginPatterns("*");
        registry.addHandler(chatService, "/ws/private/{userA}/{userB}")
                .setAllowedOriginPatterns("*");
    }

    /**
     * WebSocket 서버 컨테이너 튜닝
     *
     * - maxTextMessageBufferSize : 64KB (chat.websocket.buffer-kb) — DB TEXT 상한에 맞춤
     *   → 연결마다 미리 잡히는 메모리라 512KB로 두면 연결당 약 1.5MB를 차지함
     * - asyncSendTimeout : 5,000ms — 느린 클라이언트에 대한 전송 타임아웃
     *   → 특정 세션이 무한정 블로킹되는 현상 차단
     * - maxSessionIdleTimeout : 300,000ms (5분) — 유휴 세션 자동 정리
     *   → 고아 세션(zombie session) 누적으로 인한 메모리 누수 방지
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer(
            @Value("${chat.websocket.buffer-kb:64}") int bufferKb) {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        // Tomcat은 연결이 열릴 때 이 크기만큼 버퍼를 미리 잡는다(텍스트는 글자 수라 2배 바이트).
        // 채팅 본문은 DB TEXT(최대 65,535바이트)에 저장되므로 64KB면 충분하다.
        container.setMaxTextMessageBufferSize(bufferKb * 1024);
        container.setMaxBinaryMessageBufferSize(bufferKb * 1024);
        container.setAsyncSendTimeout(5_000L);               // 5 seconds
        container.setMaxSessionIdleTimeout(300_000L);        // 5 minutes
        return container;
    }
}