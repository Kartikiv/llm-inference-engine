package com.example.router.config;

import com.example.router.replica.ReplicaRegistry;
import com.example.router.migration.KvMigrationCoordinator;
import com.example.router.routing.AdaptiveWeightTuner;
import com.example.router.routing.RoutingEngine;
import com.example.router.routing.RoutingStrategy;
import com.example.router.migration.MigrationDecisionEngine;
import com.example.router.routing.strategies.CacheAffinityStrategy;
import com.example.router.routing.strategies.GreedyBinPackingStrategy;
import com.example.router.routing.strategies.IntelligentStrategy;
import com.example.router.routing.strategies.IntelligentNoCacheStrategy;
import com.example.router.routing.strategies.LeastQueueStrategy;
import com.example.router.routing.strategies.MELLStrategy;
import com.example.router.routing.strategies.PowerOfTwoStrategy;
import com.example.router.routing.strategies.RandomStrategy;
import com.example.router.routing.strategies.RoundRobinStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Collectors;

@Configuration
public class RouterConfig {

    @Bean
    public HttpClient httpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_2)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    @Bean
    public MigrationDecisionEngine migrationDecisionEngine(RouterProperties props) {
        RouterProperties.MigrationProperties mp = props.migration();
        if (mp != null) {
            return new MigrationDecisionEngine(mp.defaultOutputTokens(), mp.baselinePromptTokens());
        }
        return new MigrationDecisionEngine();
    }

    @Bean
    public MELLStrategy mellStrategy(AdaptiveWeightTuner weightTuner,
                                     MigrationDecisionEngine migrationDecisionEngine) {
        return new MELLStrategy(weightTuner, migrationDecisionEngine);
    }

    @Bean
    public GreedyBinPackingStrategy greedyBinPackingStrategy(RouterProperties props) {
        RouterProperties.BinPackProperties bp = props.binPack();
        if (bp != null) {
            return new GreedyBinPackingStrategy(bp.vramTokenBudget(), bp.flopTokenBudget());
        }
        return new GreedyBinPackingStrategy();
    }

    @Bean
    public Map<String, RoutingStrategy> routingStrategies(
            ReplicaRegistry registry,
            AdaptiveWeightTuner weightTuner,
            MigrationDecisionEngine migrationDecisionEngine,
            MELLStrategy mellStrategy,
            GreedyBinPackingStrategy greedyBinPackingStrategy
    ) {
        List<RoutingStrategy> strategies = List.of(
                new RoundRobinStrategy(),
                new RandomStrategy(),
                new PowerOfTwoStrategy(),
                new LeastQueueStrategy(),
                new IntelligentStrategy(weightTuner),
                new IntelligentNoCacheStrategy(),
                new CacheAffinityStrategy(weightTuner),
                mellStrategy,
                greedyBinPackingStrategy
        );
        return strategies.stream()
                .collect(Collectors.toMap(RoutingStrategy::name, Function.identity()));
    }

    @Bean
    public RoutingEngine routingEngine(
            Map<String, RoutingStrategy> strategies,
            ReplicaRegistry registry,
            RouterProperties props,
            KvMigrationCoordinator migrationCoordinator
    ) {
        return new RoutingEngine(strategies, registry, props.defaultStrategy(), migrationCoordinator);
    }
}
