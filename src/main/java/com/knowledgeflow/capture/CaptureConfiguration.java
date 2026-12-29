package com.knowledgeflow.capture;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** KF-CAP-01: propriedades da captação. */
@Configuration
@EnableConfigurationProperties(CaptureProperties.class)
public class CaptureConfiguration {
}
