package com.spatialcam.server.stream;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 테스트용 SSE 클라이언트: GET /api/stream 을 열고 받은 줄을 큐에 쌓는다. 브라우저 EventSource 대신 Bearer 헤더로 연다
 * (서버는 헤더·쿠키 둘 다 받는다). 줄 형식은 Spring SseEmitter 기준 — "event:이름", "data:JSON", ":주석".
 */
final class SseTestClient implements AutoCloseable {

    final int status;
    final HttpResponse<Stream<String>> response;
    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final CountDownLatch ended = new CountDownLatch(1);

    private SseTestClient(HttpResponse<Stream<String>> response) {
        this.response = response;
        this.status = response.statusCode();
        Thread reader = new Thread(() -> {
            try {
                response.body().forEach(lines::add);
                ended.countDown();   // 서버가 응답을 끝냈다(정상 종료)
            } catch (RuntimeException closed) {
                // close() 로 스트림을 닫으면 여기로 온다
            }
        }, "sse-test-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** 헤더가 올 때까지 기다린다 — 서버가 첫 주석 줄을 바로 보내므로 곧 돌아온다. */
    static SseTestClient open(int port, String bearer) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/stream"))
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (bearer != null) {
            req.header("Authorization", "Bearer " + bearer);
        }
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return new SseTestClient(client.send(req.build(), HttpResponse.BodyHandlers.ofLines()));
    }

    /** 이름이 name 인 이벤트의 data(JSON 문자열). within 안에 안 오면 null. 그 사이의 다른 줄은 버린다. */
    String awaitEvent(String name, Duration within) throws InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        boolean matched = false;
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            String line = lines.poll(left, TimeUnit.NANOSECONDS);
            if (line == null) {
                return null;
            }
            if (line.startsWith("event:")) {
                matched = line.substring("event:".length()).trim().equals(name);
            } else if (matched && line.startsWith("data:")) {
                return line.substring("data:".length()).trim();
            }
        }
    }

    /** 다음 이벤트의 {이름, data} — 주석·빈 줄은 건너뛴다(사이 이벤트를 버리지 않는다). within 안에 안 오면 null. */
    String[] nextEvent(Duration within) throws InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        String name = null;
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            String line = lines.poll(left, TimeUnit.NANOSECONDS);
            if (line == null) {
                return null;
            }
            if (line.startsWith("event:")) {
                name = line.substring("event:".length()).trim();
            } else if (name != null && line.startsWith("data:")) {
                return new String[] {name, line.substring("data:".length()).trim()};
            }
        }
    }

    /** ":text" 주석 줄이 within 안에 오는가. */
    boolean awaitComment(String text, Duration within) throws InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            String line = lines.poll(left, TimeUnit.NANOSECONDS);
            if (line == null) {
                return false;
            }
            if (line.startsWith(":") && line.substring(1).trim().equals(text)) {
                return true;
            }
        }
    }

    /** 서버가 연결을 끝냈는가(본문 끝까지 읽음) — within 안에. */
    boolean awaitEnd(Duration within) throws InterruptedException {
        return ended.await(within.toNanos(), TimeUnit.NANOSECONDS);
    }

    @Override
    public void close() {
        response.body().close();
    }
}
