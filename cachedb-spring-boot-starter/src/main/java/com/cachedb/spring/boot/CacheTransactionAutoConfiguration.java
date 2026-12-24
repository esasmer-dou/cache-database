package com.reactor.cachedb.spring.boot;

import com.reactor.cachedb.annotations.CacheTransactional;
import com.reactor.cachedb.core.api.*;
import com.reactor.cachedb.starter.CacheDatabase;
import com.reactor.cachedb.starter.CacheTransactionTemplate;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

/** Annotations are resolved once at startup, never scanned for each mutation. */
@AutoConfiguration(after = CacheDatabaseSpringBootAutoConfiguration.class)
@ConditionalOnClass(ProxyFactory.class)
@ConditionalOnBean(CacheDatabase.class)
public class CacheTransactionAutoConfiguration {
    private record BoundaryPlan(boolean awaitDurable, Duration timeout, boolean returnsReceipt) {}

    @Bean @ConditionalOnMissingBean
    CacheTransactionTemplate cacheTransactionTemplate(CacheDatabase database) { return new CacheTransactionTemplate(database); }

    @Bean
    static BeanPostProcessor cacheTransactionBoundaries(ObjectProvider<CacheDatabase> databases) {
        return new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) {
                Class<?> type = org.springframework.aop.support.AopUtils.getTargetClass(bean);
                if (type.getName().startsWith("com.reactor.cachedb.")) return bean;
                var rawDefinitions = new HashMap<Method, BoundaryPlan>();
                var classDefinition = AnnotatedElementUtils.findMergedAnnotation(type, CacheTransactional.class);
                for (Method method : ReflectionUtils.getUniqueDeclaredMethods(type)) {
                    var definition = AnnotatedElementUtils.findMergedAnnotation(method, CacheTransactional.class);
                    if (definition == null) definition = classDefinition;
                    if (definition == null || !Modifier.isPublic(method.getModifiers())
                            || Modifier.isStatic(method.getModifiers()) || method.getDeclaringClass() == Object.class) continue;
                    if (Modifier.isFinal(method.getModifiers()) || Modifier.isFinal(type.getModifiers()))
                        throw new IllegalStateException("@CacheTransactional requires nonfinal public service methods: " + method);
                    long timeoutMillis = definition.timeoutMillis();
                    if (timeoutMillis < 1 || timeoutMillis > 300_000)
                        throw new IllegalArgumentException("Transaction timeout must be 1..300000ms");
                    if (java.util.concurrent.Future.class.isAssignableFrom(method.getReturnType())
                            || java.util.concurrent.CompletionStage.class.isAssignableFrom(method.getReturnType())
                            || java.util.stream.BaseStream.class.isAssignableFrom(method.getReturnType()))
                        throw new IllegalStateException("CacheDB units of work are synchronous, not deferred: " + method);
                    rawDefinitions.put(method, new BoundaryPlan(
                            definition.awaitDurable(),
                            Duration.ofMillis(timeoutMillis),
                            method.getReturnType() == CacheWriteBatchReceipt.class));
                }
                if (rawDefinitions.isEmpty()) return bean;
                for (Class<?> contract : org.springframework.util.ClassUtils.getAllInterfacesForClass(type)) {
                    for (Method method : contract.getMethods()) {
                        var implementation = ReflectionUtils.findMethod(type, method.getName(), method.getParameterTypes());
                        var plan = rawDefinitions.get(implementation);
                        if (plan != null) rawDefinitions.put(method, plan);
                    }
                }
                final Map<Method, BoundaryPlan> definitions = Map.copyOf(rawDefinitions);
                final java.util.concurrent.atomic.AtomicReference<CacheDatabase> cachedDatabase =
                        new java.util.concurrent.atomic.AtomicReference<>();
                MethodInterceptor boundary = invocation -> {
                    var definition = definitions.get(invocation.getMethod());
                    if (definition == null) return invocation.proceed();
                    var database = cachedDatabase.get();
                    if (database == null) {
                        database = databases.getObject();
                        cachedDatabase.compareAndSet(null, database);
                    }
                    Object result; CacheWriteBatchReceipt receipt;
                    try (var work = CacheUnitOfWork.begin(database.entityRegistry(), database.writeBatch())) {
                        result = invocation.proceed(); receipt = work.commit();
                    }
                    if (definition.awaitDurable() && !database.awaitDurable(receipt, definition.timeout()))
                        throw new com.reactor.cachedb.core.repository.CacheTransactionDurabilityTimeoutException(receipt, definition.timeout());
                    return definition.returnsReceipt() ? receipt : result;
                };
                var advisor = new org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor(boundary) {
                    @Override public boolean matches(Method method, Class<?> targetClass) {
                        return definitions.containsKey(method);
                    }
                };
                if (bean instanceof org.springframework.aop.framework.Advised advised) {
                    if (advised.isFrozen()) throw new IllegalStateException("Cannot attach @CacheTransactional to a frozen proxy: " + name);
                    advised.addAdvisor(advisor); return bean;
                }
                var factory = new ProxyFactory(bean); factory.setProxyTargetClass(true);
                factory.addAdvisor(advisor);
                return factory.getProxy(type.getClassLoader());
            }
        };
    }
}
