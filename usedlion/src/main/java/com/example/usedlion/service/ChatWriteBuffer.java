package com.example.usedlion.service;

import com.example.usedlion.entity.Chat;
import com.example.usedlion.repository.ChatRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 채팅 메시지 모아서 저장하기 (group commit)
 *
 * 문제: 메시지마다 INSERT + COMMIT 을 따로 하면, 커밋마다 디스크 기록을 기다리느라
 *      DB 커넥션 10개가 전부 커밋 대기에 묶이고 나머지 요청 스레드는 커넥션을 기다린다.
 *      (k6 1,500명 부하에서 스레드 덤프로 확인: 커밋 대기 10개, 커넥션 대기 190개)
 *
 * 방법: 요청 스레드는 메시지를 큐에 넣고 바로 돌아간다. 저장 전담 스레드가
 *      커밋하는 동안 쌓인 메시지를 한 번에 꺼내 트랜잭션 하나로 저장하고, 커밋이 끝나면
 *      메시지마다 콜백(브로드캐스트)을 부른다.
 *      - 한가할 때는 1건씩 바로 저장되므로 추가 지연이 없다.
 *      - 바쁠수록 한 번에 묶이는 건수가 늘어나 커밋 횟수가 줄어든다.
 *      - 저장 스레드는 방 번호로 나눈다(기본 4개). 같은 방은 늘 같은 스레드가 맡으므로
 *        방 안의 순서는 지켜지고, 다른 방끼리는 동시에 커밋한다.
 *      - 큐가 가득 차면 받지 않고 false 를 돌려준다(메모리가 끝없이 늘지 않게).
 */
@Log4j2
@Component
public class ChatWriteBuffer {

    public record Pending(Chat chat, Consumer<Chat> onSaved, Runnable onFailed) {}

    private final ChatRepository chatRepository;
    private final TransactionTemplate tx;
    private final BlockingQueue<Pending>[] queues;
    private final Thread[] workers;
    private final int maxBatch;
    private volatile boolean running = true;

    public ChatWriteBuffer(ChatRepository chatRepository,
                           PlatformTransactionManager transactionManager,
                           @Value("${chat.persist.queue-capacity:20000}") int capacity,
                           @Value("${chat.persist.max-batch:500}") int maxBatch,
                           @Value("${chat.persist.writers:4}") int writers) {
        this.chatRepository = chatRepository;
        this.tx = new TransactionTemplate(transactionManager);
        this.maxBatch = maxBatch;
        @SuppressWarnings("unchecked")
        BlockingQueue<Pending>[] qs = new BlockingQueue[writers];
        this.queues = qs;
        this.workers = new Thread[writers];
        for (int i = 0; i < writers; i++) {
            BlockingQueue<Pending> q = new ArrayBlockingQueue<>(Math.max(1, capacity / writers));
            queues[i] = q;
            workers[i] = new Thread(() -> loop(q), "chat-writer-" + i);
            workers[i].setDaemon(true);
        }
    }

    @PostConstruct
    void start() {
        for (Thread w : workers) w.start();
    }

    /** 저장 대기열에 넣는다. 같은 방은 같은 대기열로 간다. 가득 차 있으면 false. */
    public boolean submit(Chat chat, Consumer<Chat> onSaved, Runnable onFailed) {
        int key = chat.getPostId();
        return queues[Math.floorMod(key, queues.length)].offer(new Pending(chat, onSaved, onFailed));
    }

    private void loop(BlockingQueue<Pending> queue) {
        List<Pending> batch = new ArrayList<>(maxBatch);
        while (running || !queue.isEmpty()) {
            try {
                Pending first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                queue.drainTo(batch, maxBatch - 1);
                flush(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                log.error("채팅 저장 루프 오류", t);
            } finally {
                batch.clear();
            }
        }
    }

    private void flush(List<Pending> batch) {
        try {
            tx.executeWithoutResult(status -> {
                for (Pending p : batch) chatRepository.save(p.chat());
            });
        } catch (Exception e) {
            log.error("채팅 {}건 일괄 저장 실패", batch.size(), e);
            batch.forEach(p -> runQuietly(p.onFailed()));
            return;
        }
        for (Pending p : batch) {
            try {
                p.onSaved().accept(p.chat());
            } catch (Exception e) {
                log.warn("저장 후 처리 실패 id={}", p.chat().getMsgId(), e);
            }
        }
    }

    private static void runQuietly(Runnable r) {
        try { r.run(); } catch (Exception ignored) { }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;          // 남은 메시지는 저장하고 끝낸다
        for (Thread w : workers) w.join(5_000);
    }
}
