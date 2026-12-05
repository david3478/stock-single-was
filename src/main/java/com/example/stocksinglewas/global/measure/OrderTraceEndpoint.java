package com.example.stocksinglewas.global.measure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import com.example.stocksinglewas.global.config.MeasureProperties;

/**
 * 주문별 구간 기록을 꺼내는 관리 엔드포인트(ADR 0017). {@code /actuator/ordertrace}.
 * 기록이 수십 MB가 될 수 있어 응답으로 보내지 않고 컨테이너 안 파일로 쓴다. 측정 스크립트가 파일을 복사해 간다.
 * 관리 포트로만 열리고(앱 포트는 Nginx가 /api만 전달한다), 경로는 설정으로만 정한다.
 */
@Component
@Endpoint(id = "ordertrace")
public class OrderTraceEndpoint {

    private final OrderStageRecorder recorder;
    private final MeasureProperties props;
    private final Path exportDir;

    public OrderTraceEndpoint(OrderStageRecorder recorder, MeasureProperties props,
                              @Value("${trading.measure.export-dir:/tmp}") String exportDir) {
        this.recorder = recorder;
        this.props = props;
        this.exportDir = Path.of(exportDir);
    }

    @ReadOperation
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", props.enabled());
        result.put("orders", recorder.traceSize());
        result.put("capacity", props.traceCapacity());
        return result;
    }

    /** 지금까지의 기록을 {@code order-trace-<epoch ms>.csv}로 쓴다. 기록은 비우지 않는다(실패하면 다시 내보낼 수 있게). */
    @WriteOperation
    public Map<String, Object> export() {
        Path file = exportDir.resolve("order-trace-" + System.currentTimeMillis() + ".csv");
        int orders;
        try (Writer out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            orders = recorder.exportCsv(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("file", file.toString());
        result.put("orders", orders);
        return result;
    }

    @DeleteOperation
    public Map<String, Object> clear() {
        recorder.clear();
        return status();
    }
}
