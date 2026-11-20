package com.pe.pivot.customer.infrastructure.adapter.out.cache;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pe.pivot.customer.domain.model.Customer;
import com.pe.pivot.customer.domain.port.out.CustomerRepositoryPort;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Mono;

/**
 * Unit tests for {@link CachedCustomerRepositoryAdapter}.
 * Verifies the cache-aside strategy, the fail-open behaviour when Redis is unavailable and the
 * delegation of the operations that must always hit MongoDB.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Should be able to cache customers through Redis")
class CachedCustomerRepositoryAdapterTest {

  private static final String CUSTOMER_ID = "customer-1";
  private static final String DOCUMENT_NUMBER = "12345678";
  private static final String ID_KEY = "customer:id:" + CUSTOMER_ID;
  private static final String DOC_KEY = "customer:doc:" + DOCUMENT_NUMBER;
  private static final Duration TTL = Duration.ofMinutes(15);

  @Mock
  private CustomerRepositoryPort delegate;

  @Mock
  private ReactiveRedisTemplate<String, Customer> redisTemplate;

  @Mock
  private ReactiveValueOperations<String, Customer> valueOperations;

  private CachedCustomerRepositoryAdapter adapter;

  private Customer customer;

  @BeforeEach
  void setUp() {
    adapter = new CachedCustomerRepositoryAdapter(delegate, redisTemplate);
    customer = Customer.builder()
            .id(CUSTOMER_ID)
            .documentNumber(DOCUMENT_NUMBER)
            .firstName("Ada")
            .build();
    // The template is only resolved when a cache operation is performed
    lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
  }

  @Test
  @DisplayName("Should be saved and cached under the id and document number keys")
  void shouldBeSavedAndCachedUnderIdAndDocumentNumberKeys() {
    // (happy path)
    // Arrange
    when(delegate.save(customer)).thenReturn(Single.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL)).thenReturn(Mono.just(true));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Single<Customer> result = adapter.save(customer);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValueCount(1)
            .assertValue(customer)
            .assertComplete();
    verify(delegate).save(customer);
    verify(valueOperations).set(ID_KEY, customer, TTL);
    verify(valueOperations).set(DOC_KEY, customer, TTL);
  }

  @Test
  @DisplayName("Should be returned even when the cache write fails")
  void shouldBeReturnedEvenWhenCacheWriteFails() {
    // (error: Redis write failure, fail-open)
    // Arrange
    when(delegate.save(customer)).thenReturn(Single.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL))
            .thenReturn(Mono.error(new IllegalStateException("redis down")));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Single<Customer> result = adapter.save(customer);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValueCount(1)
            .assertValue(customer)
            .assertComplete();
  }

  @Test
  @DisplayName("Should be cached only under the available key when fields are missing")
  void shouldBeCachedOnlyUnderAvailableKeyWhenFieldsAreMissing() {
    // Arrange
    Customer partial = Customer.builder().id(CUSTOMER_ID).build();
    when(delegate.save(partial)).thenReturn(Single.just(partial));
    when(valueOperations.set(ID_KEY, partial, TTL)).thenReturn(Mono.just(true));

    // Act
    Single<Customer> result = adapter.save(partial);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValue(partial)
            .assertComplete();
    verify(valueOperations).set(ID_KEY, partial, TTL);
    verify(valueOperations, never()).set(eq(DOC_KEY), any(Customer.class), eq(TTL));
  }

  @Test
  @DisplayName("Should be propagated when the persistence save fails")
  void shouldBePropagatedWhenPersistenceSaveFails() {
    // (error: MongoDB save failure)
    // Arrange
    when(delegate.save(customer))
            .thenReturn(Single.error(new IllegalStateException("mongo down")));

    // Act
    Single<Customer> result = adapter.save(customer);

    // Assert
    result.test()
            .assertNoValues()
            .assertError(IllegalStateException.class)
            .assertNotComplete();
    verify(valueOperations, never()).set(anyString(), any(Customer.class), eq(TTL));
  }

  @Test
  @DisplayName("Should be delegated to the database when retrieving every customer")
  void shouldBeDelegatedToDatabaseWhenRetrievingEveryCustomer() {
    // Arrange
    Customer second = Customer.builder().id("customer-2").build();
    when(delegate.findAll()).thenReturn(Flowable.just(customer, second));

    // Act
    Flowable<Customer> result = adapter.findAll();

    // Assert
    result.test()
            .assertNoErrors()
            .assertValues(customer, second)
            .assertValueCount(2)
            .assertComplete();
    verify(delegate).findAll();
    verify(valueOperations, never()).get(anyString());
  }

  @Test
  @DisplayName("Should be served from the cache when the id is present")
  void shouldBeServedFromCacheWhenIdIsPresent() {
    // Arrange
    when(valueOperations.get(ID_KEY)).thenReturn(Mono.just(customer));

    // Act
    Maybe<Customer> result = adapter.findById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValueCount(1)
            .assertValue(customer)
            .assertComplete();
    verify(delegate, never()).findById(CUSTOMER_ID);
  }

  @Test
  @DisplayName("Should be read from the database and cached when the id is missing in Redis")
  void shouldBeReadFromDatabaseAndCachedWhenIdIsMissingInRedis() {
    // Arrange
    when(valueOperations.get(ID_KEY)).thenReturn(Mono.empty());
    when(delegate.findById(CUSTOMER_ID)).thenReturn(Maybe.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL)).thenReturn(Mono.just(true));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Maybe<Customer> result = adapter.findById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValueCount(1)
            .assertValue(customer)
            .assertComplete();
    verify(delegate).findById(CUSTOMER_ID);
    verify(valueOperations).set(ID_KEY, customer, TTL);
  }

  @Test
  @DisplayName("Should be completed empty when the id is neither cached nor persisted")
  void shouldBeCompletedEmptyWhenIdIsNeitherCachedNorPersisted() {
    // (error: customer not found)
    // Arrange
    when(valueOperations.get(ID_KEY)).thenReturn(Mono.empty());
    when(delegate.findById(CUSTOMER_ID)).thenReturn(Maybe.empty());

    // Act
    Maybe<Customer> result = adapter.findById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertNoValues()
            .assertComplete();
  }

  @Test
  @DisplayName("Should be read from the database when Redis fails on the id lookup")
  void shouldBeReadFromDatabaseWhenRedisFailsOnIdLookup() {
    // (error: Redis read failure, fail-open)
    // Arrange
    when(valueOperations.get(ID_KEY))
            .thenReturn(Mono.error(new IllegalStateException("redis down")));
    when(delegate.findById(CUSTOMER_ID)).thenReturn(Maybe.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL)).thenReturn(Mono.just(true));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Maybe<Customer> result = adapter.findById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValueCount(1)
            .assertValue(customer)
            .assertComplete();
    verify(delegate).findById(CUSTOMER_ID);
  }

  @Test
  @DisplayName("Should be served from the cache when the document number is present")
  void shouldBeServedFromCacheWhenDocumentNumberIsPresent() {
    // Arrange
    when(valueOperations.get(DOC_KEY)).thenReturn(Mono.just(customer));

    // Act
    Maybe<Customer> result = adapter.findByDocumentNumber(DOCUMENT_NUMBER);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValue(customer)
            .assertComplete();
    verify(delegate, never()).findByDocumentNumber(DOCUMENT_NUMBER);
  }

  @Test
  @DisplayName("Should be read from the database and cached when the document number is missing")
  void shouldBeReadFromDatabaseAndCachedWhenDocumentNumberIsMissing() {
    // Arrange
    when(valueOperations.get(DOC_KEY)).thenReturn(Mono.empty());
    when(delegate.findByDocumentNumber(DOCUMENT_NUMBER)).thenReturn(Maybe.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL)).thenReturn(Mono.just(true));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Maybe<Customer> result = adapter.findByDocumentNumber(DOCUMENT_NUMBER);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValue(customer)
            .assertComplete();
    verify(delegate).findByDocumentNumber(DOCUMENT_NUMBER);
    verify(valueOperations).set(DOC_KEY, customer, TTL);
  }

  @Test
  @DisplayName("Should be read from the database when Redis fails on the document lookup")
  void shouldBeReadFromDatabaseWhenRedisFailsOnDocumentLookup() {
    // (error: Redis read failure, fail-open)
    // Arrange
    when(valueOperations.get(DOC_KEY))
            .thenReturn(Mono.error(new IllegalStateException("redis down")));
    when(delegate.findByDocumentNumber(DOCUMENT_NUMBER)).thenReturn(Maybe.just(customer));
    when(valueOperations.set(ID_KEY, customer, TTL)).thenReturn(Mono.just(true));
    when(valueOperations.set(DOC_KEY, customer, TTL)).thenReturn(Mono.just(true));

    // Act
    Maybe<Customer> result = adapter.findByDocumentNumber(DOCUMENT_NUMBER);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValue(customer)
            .assertComplete();
    verify(delegate).findByDocumentNumber(DOCUMENT_NUMBER);
  }

  @Test
  @DisplayName("Should be delegated to the database when checking a document number")
  void shouldBeDelegatedToDatabaseWhenCheckingDocumentNumber() {
    // Arrange
    when(delegate.existsByDocumentNumber(DOCUMENT_NUMBER)).thenReturn(Single.just(true));

    // Act
    Single<Boolean> result = adapter.existsByDocumentNumber(DOCUMENT_NUMBER);

    // Assert
    result.test()
            .assertNoErrors()
            .assertValue(true)
            .assertComplete();
    verify(delegate).existsByDocumentNumber(DOCUMENT_NUMBER);
    verify(valueOperations, never()).get(anyString());
  }

  @Test
  @DisplayName("Should be deleted and evicted from the cache when deleting by id")
  void shouldBeDeletedAndEvictedFromCacheWhenDeletingById() {
    // Arrange
    when(delegate.deleteById(CUSTOMER_ID)).thenReturn(Completable.complete());
    when(redisTemplate.delete(ID_KEY)).thenReturn(Mono.just(1L));

    // Act
    Completable result = adapter.deleteById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertComplete();
    verify(delegate).deleteById(CUSTOMER_ID);
    verify(redisTemplate).delete(ID_KEY);
  }

  @Test
  @DisplayName("Should be completed even when the cache eviction fails")
  void shouldBeCompletedEvenWhenCacheEvictionFails() {
    // (error: Redis eviction failure, fail-open)
    // Arrange
    when(delegate.deleteById(CUSTOMER_ID)).thenReturn(Completable.complete());
    when(redisTemplate.delete(ID_KEY))
            .thenReturn(Mono.error(new IllegalStateException("redis down")));

    // Act
    Completable result = adapter.deleteById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertNoErrors()
            .assertComplete();
    verify(delegate).deleteById(CUSTOMER_ID);
  }

  @Test
  @DisplayName("Should be propagated when the persistence deletion fails")
  void shouldBePropagatedWhenPersistenceDeletionFails() {
    // (error: MongoDB deletion failure)
    // Arrange
    when(delegate.deleteById(CUSTOMER_ID))
            .thenReturn(Completable.error(new IllegalStateException("mongo down")));
    when(redisTemplate.delete(ID_KEY)).thenReturn(Mono.just(1L));

    // Act
    Completable result = adapter.deleteById(CUSTOMER_ID);

    // Assert
    result.test()
            .assertError(IllegalStateException.class)
            .assertNotComplete();
    verify(delegate).deleteById(CUSTOMER_ID);
  }
}
