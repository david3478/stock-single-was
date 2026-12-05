package com.example.stocksinglewas.global.measure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.stocksinglewas.global.config.MeasureProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class MeasuringDataSourceTest {

    private final AtomicLong nanos = new AtomicLong();
    private final DataSource delegate = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private SimpleMeterRegistry meters;
    private OrderStageRecorder recorder;
    private MeasuringDataSource dataSource;

    @BeforeEach
    void setUp() throws SQLException {
        meters = new SimpleMeterRegistry();
        recorder = new OrderStageRecorder(meters, new MeasureProperties(false, 10), nanos::get, () -> 0L);
        dataSource = new MeasuringDataSource(delegate, () -> recorder);
        when(delegate.getConnection()).thenAnswer(inv -> {
            nanos.addAndGet(4_000_000);
            return connection;
        });
    }

    private double ms(Stage stage) {
        return meters.get("order.stage").tag("stage", stage.name()).timer().totalTime(TimeUnit.MILLISECONDS);
    }

    @Test
    void 커넥션을_얻는_데_걸린_시간을_작업의_커넥션_구간으로_기록한다() throws SQLException {
        recorder.beginWork(Stage.C0);
        assertThat(dataSource.getConnection()).isSameAs(connection);
        recorder.flushBatch(java.util.List.of(1L));

        assertThat(ms(Stage.C0)).isEqualTo(4.0);
    }

    @Test
    void 커넥션을_얻지_못하면_예외를_그대로_던지고_기록하지_않는다() throws SQLException {
        when(delegate.getConnection()).thenThrow(new SQLException("pool exhausted"));
        recorder.beginWork(Stage.C0);

        assertThatThrownBy(() -> dataSource.getConnection()).hasMessage("pool exhausted");
        recorder.flushBatch(java.util.List.of(1L));
        assertThat(meters.get("order.stage").tag("stage", "C0").timer().count()).isZero();
    }
}
