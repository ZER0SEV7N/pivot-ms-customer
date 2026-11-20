package com.pe.pivot.customer.infrastructure.config;

import com.pe.pivot.customer.domain.model.Customer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * Reactive Redis configuration for caching Customer master data in Spring Boot 4.
 */
@Configuration
public class RedisConfig {

  /**
   * Builds a ReactiveRedisTemplate configured with JacksonJsonRedisSerializer for Customer models.
   *
   * @param factory the reactive Redis connection factory
   * @return configured ReactiveRedisTemplate instance
   */
  @Bean
  public ReactiveRedisTemplate<String, Customer> customerRedisTemplate(
          ReactiveRedisConnectionFactory factory) {
    StringRedisSerializer keySerializer = new StringRedisSerializer();
    JacksonJsonRedisSerializer<Customer> valueSerializer =
            new JacksonJsonRedisSerializer<>(Customer.class);

    // Create a RedisSerializationContext with the specified key and value serializers
    RedisSerializationContext<String, Customer> serializationContext =
            RedisSerializationContext.<String, Customer>newSerializationContext(keySerializer)
                    .value(valueSerializer)
                    .hashKey(keySerializer)
                    .hashValue(valueSerializer)
                    .build();

    return new ReactiveRedisTemplate<>(factory, serializationContext);
  }
}