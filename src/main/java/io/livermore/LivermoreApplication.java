package io.livermore;

import io.livermore.config.LivermoreProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(LivermoreProperties.class)
public class LivermoreApplication {

	public static void main(String[] args) {
		SpringApplication.run(LivermoreApplication.class, args);
	}

}
