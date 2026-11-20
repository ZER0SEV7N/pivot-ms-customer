package com.pe.pivot.customer.infrastructure.adapter.out.cache;

import com.pe.pivot.customer.domain.model.Customer;
import com.pe.pivot.customer.domain.port.out.CustomerRepositoryPort;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.adapter.rxjava.RxJava3Adapter;
import reactor.core.publisher.Mono;

/**
 * Decorator around CustomerRepositoryPort that adds Reactive Cache-Aside via Redis
 * while keeping MongoDB persistence isolated in CustomerPersistenceAdapter (SRP & OCP).
 */
@Slf4j
@Primary
@Component
public class CachedCustomerRepositoryAdapter implements CustomerRepositoryPort {

  private static final String CACHE_KEY_ID_PREFIX = "customer:id:";
  private static final String CACHE_KEY_DOC_PREFIX = "customer:doc:";
  private static final Duration CACHE_TTL = Duration.ofMinutes(15);

  private final CustomerRepositoryPort delegate;
  private final ReactiveRedisTemplate<String, Customer> customerRedisTemplate;

  /**
   * Builds the caching decorator wrapping the MongoDB persistence adapter.
   *
   * @param delegate the underlying MongoDB CustomerRepositoryPort implementation
   * @param customerRedisTemplate the reactive Redis template for Customer caching
   */
  public CachedCustomerRepositoryAdapter(
          @Qualifier("customerPersistenceAdapter") CustomerRepositoryPort delegate,
          ReactiveRedisTemplate<String, Customer> customerRedisTemplate) {
    this.delegate = delegate;
    this.customerRedisTemplate = customerRedisTemplate;
  }

  /**
   * Delegates persistence to MongoDB and refreshes both Redis cache Keys.
   *
   * @param customer the domain customer to save
   * @return Single emitting the persisted customer
   */
  @Override
  public Single<Customer> save(Customer customer) {
    return delegate.save(customer)
            .flatMap(this::cacheCustomer);
  }

  /**
   * Delegates full collection retrieval directly to MongoDB.
   *
   * @return Flowable emitting all customers
   */
  @Override
  public Flowable<Customer> findAll() {
    return delegate.findAll();
  }

  /**
   * Finds a customer by ID using Reactive Cache-Aside with fail-open fallback to MongoDB.
   *
   * @param id the customer identifier
   * @return Maybe emitting the found customer, or empty if not found
   */
  @Override
  public Maybe<Customer> findById(String id) {
    String cacheKey = CACHE_KEY_ID_PREFIX + id;
    return getFromCache(cacheKey)
            .switchIfEmpty(Maybe.defer(() -> delegate.findById(id)
                    .flatMap(customer -> cacheCustomer(customer).toMaybe()))
            );
  }

  /**
   * Finds a customer by document number using Reactive Cache-Aside with fallback to MongoDB.
   *
   * @param documentNumber the customer identity document number
   * @return Maybe emitting the found customer, or empty if not found
   */
  @Override
  public Maybe<Customer> findByDocumentNumber(String documentNumber) {
    String cacheKey = CACHE_KEY_DOC_PREFIX + documentNumber;
    return getFromCache(cacheKey)
            .switchIfEmpty(Maybe.defer(() -> delegate.findByDocumentNumber(documentNumber)
                    .flatMap(customer -> cacheCustomer(customer).toMaybe()))
            );
  }

  /**
   * Delegates existence checks directly to MongoDB to guarantee strong uniqueness consistency.
   *
   * @param documentNumber the document number to check
   * @return Single emitting true if exists, false otherwise
   */
  @Override
  public Single<Boolean> existsByDocumentNumber(String documentNumber) {
    return delegate.existsByDocumentNumber(documentNumber);
  }

  /**
   * Delegates deletion to MongoDB and evicts the customer ID entry from Redis.
   *
   * @param id the customer identifier to delete
   * @return Completable completing once deletion and eviction finish
   */
  @Override
  public Completable deleteById(String id) {
    return delegate.deleteById(id)
            .andThen(evictFromCache(CACHE_KEY_ID_PREFIX + id));
  }

  /**
   * Attempts to read a Customer from Redis, falling back to empty if Redis is unavailable.
   *
   * @param key the Redis cache key
   * @return Maybe emitting the cached Customer or empty on miss/error
   */
  private Maybe<Customer> getFromCache(String key) {
    return RxJava3Adapter.monoToMaybe(
            customerRedisTemplate.opsForValue().get(key)
                    .doOnNext(customer -> log.debug("Cache hit for key: {}", key))
                    .onErrorResume(ex -> {
                      log.warn("Redis read failed for key {}, falling back to MongoDB: {}",
                              key, ex.getMessage());
                      return Mono.empty();
                    })
    );
  }

  /**
   * Stores a Customer under both ID and document number keys with TTL.
   *
   * @param customer the Customer to cache
   * @return Single emitting the original Customer even if Redis write fails
   */
  private Single<Customer> cacheCustomer(Customer customer) {
    // Cache by ID if available
    Mono<Boolean> putById = customer.getId() != null
            ? customerRedisTemplate.opsForValue()
            .set(CACHE_KEY_ID_PREFIX + customer.getId(), customer, CACHE_TTL)
            : Mono.just(false);

    // Cache by document number if available
    Mono<Boolean> putByDoc = customer.getDocumentNumber() != null
            ? customerRedisTemplate.opsForValue()
            .set(CACHE_KEY_DOC_PREFIX + customer.getDocumentNumber(), customer, CACHE_TTL)
            : Mono.just(false);

    // Return a Single that completes when both cache writes finish,
    // ignoring errors to avoid blocking the main flow.
    return RxJava3Adapter.monoToSingle(
            Mono.when(putById, putByDoc)
                    .onErrorResume(ex -> {
                      log.warn("Redis write failed for customer {}: {}",
                              customer.getId(), ex.getMessage());
                      return Mono.empty();
                    })
                    .thenReturn(customer)
    );
  }

  /**
   * Evicts a key from Redis without failing the flow if Redis is unavailable.
   *
   * @param key the Redis key to delete
   * @return Completable completing after the eviction attempt
   */
  private Completable evictFromCache(String key) {
    return RxJava3Adapter.monoToCompletable(
            customerRedisTemplate.delete(key)
                    .onErrorResume(ex -> {
                      log.warn("Redis eviction failed for key {}: {}", key, ex.getMessage());
                      return Mono.just(0L);
                    })
                    .then()
    );
  }
}
