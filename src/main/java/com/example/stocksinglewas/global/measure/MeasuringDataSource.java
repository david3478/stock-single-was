package com.example.stocksinglewas.global.measure;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * 커넥션 획득 시간을 구간기록기에 알리는 DataSource(ADR 0017 A1·C0). 커넥션 풀(HikariCP)을 감싼다.
 * {@link DelegatingDataSource}라 Spring Boot가 안쪽 풀을 찾아 풀 지표(hikaricp.*)를 그대로 등록한다.
 * 기록기는 처음 쓸 때 찾는다. DataSource를 감싸는 시점에 기록기(와 MeterRegistry)를 일찍 만들지 않기 위해서다.
 */
public class MeasuringDataSource extends DelegatingDataSource {

    private final Supplier<OrderStageRecorder> recorder;

    public MeasuringDataSource(DataSource target, Supplier<OrderStageRecorder> recorder) {
        super(target);
        this.recorder = recorder;
    }

    @Override
    public Connection getConnection() throws SQLException {
        OrderStageRecorder r = recorder.get();
        long start = r.now();
        Connection c = obtainTargetDataSource().getConnection();
        r.connectionAcquired(start, r.now());
        return c;
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        OrderStageRecorder r = recorder.get();
        long start = r.now();
        Connection c = obtainTargetDataSource().getConnection(username, password);
        r.connectionAcquired(start, r.now());
        return c;
    }
}
