package com.example.stocksinglewas.global.config;

import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.stocksinglewas.global.measure.MeasuringDataSource;
import com.example.stocksinglewas.global.measure.OrderStageRecorder;

/** 측정 구성(ADR 0017). 앱의 DataSource를 커넥션 획득 시간을 재는 DataSource로 감싼다. */
@Configuration(proxyBeanMethods = false)
public class MeasureConfig {

    /** static: 후처리기는 다른 빈보다 먼저 만들어지므로 이 설정 클래스까지 일찍 만들지 않게 한다. */
    @Bean
    static BeanPostProcessor measuringDataSourceWrapper(ObjectProvider<OrderStageRecorder> recorder) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof DataSource ds && !(bean instanceof MeasuringDataSource)) {
                    return new MeasuringDataSource(ds, new Supplier<>() {
                        // 커넥션마다 빈을 찾지 않도록 처음 찾은 것을 둔다
                        private volatile OrderStageRecorder found;

                        @Override
                        public OrderStageRecorder get() {
                            OrderStageRecorder r = found;
                            if (r == null) {
                                r = recorder.getObject();
                                found = r;
                            }
                            return r;
                        }
                    });
                }
                return bean;
            }
        };
    }
}
