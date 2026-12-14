package pl.fablablodz.thebrain;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TheBrainApplication {

    public static void main(String[] args) {
        SpringApplication.run(TheBrainApplication.class, args);
    }
}
