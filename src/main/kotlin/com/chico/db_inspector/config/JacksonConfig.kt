package com.chico.dbinspector.config

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.DeserializationFeature

@Configuration
class JacksonConfig {

    // Jackson 3 passou a rejeitar null em tipo primitivo; Jackson 2 (Boot 3) convertia para o valor padrao (false/0).
    @Bean
    fun nullForPrimitivesCompatibility() = JsonMapperBuilderCustomizer { builder ->
        builder.disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    }
}
