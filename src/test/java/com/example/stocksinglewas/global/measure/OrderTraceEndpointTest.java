package com.example.stocksinglewas.global.measure;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.example.stocksinglewas.global.config.MeasureProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class OrderTraceEndpointTest {

    @TempDir
    Path dir;

    OrderStageRecorder recorder;
    OrderTraceEndpoint endpoint;

    @BeforeEach
    void setUp() {
        recorder = new OrderStageRecorder(new SimpleMeterRegistry(), new MeasureProperties(true, 10));
        endpoint = new OrderTraceEndpoint(recorder, new MeasureProperties(true, 10), dir.toString());
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A2, () -> { });
        recorder.bindOrder(1, 10, "c-1", "AAA");
        recorder.flushRequest();
    }

    @Test
    void 상태는_측정_설정과_기록한_주문_수다() {
        assertThat(endpoint.status()).containsEntry("enabled", true).containsEntry("orders", 1).containsEntry("capacity", 10);
    }

    @Test
    void 내보내면_주문별_기록을_파일로_쓰고_경로와_주문_수를_돌려준다() throws IOException {
        Map<String, Object> result = endpoint.export();

        Path file = Path.of((String) result.get("file"));
        assertThat(file.getParent()).isEqualTo(dir);
        assertThat(result).containsEntry("orders", 1);
        assertThat(Files.readAllLines(file)).hasSize(2)
                .first().isEqualTo(OrderStageRecorder.CSV_HEADER);
    }

    @Test
    void 비우면_기록한_주문이_없다() {
        endpoint.clear();

        assertThat(endpoint.status()).containsEntry("orders", 0);
    }
}
