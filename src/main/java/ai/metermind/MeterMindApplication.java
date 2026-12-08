package ai.metermind;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class MeterMindApplication {
    public static void main(String[] args) {
        SpringApplication.run(MeterMindApplication.class, args);
    }
}
