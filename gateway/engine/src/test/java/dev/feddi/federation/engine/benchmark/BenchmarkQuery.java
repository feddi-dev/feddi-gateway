package dev.feddi.federation.engine.benchmark;

import dev.feddi.federation.engine.executor.ResponseShape;
import dev.feddi.federation.engine.planner.ExecutionPlan;
import dev.feddi.federation.engine.planner.OperationPlanner;
import dev.feddi.federation.engine.query.Operation;
import dev.feddi.federation.engine.query.OperationNormalizer;
import dev.feddi.federation.engine.testcase.TestCaseLoader;
import graphql.language.OperationDefinition;
import graphql.parser.Parser;

record BenchmarkQuery(ExecutionPlan plan, ResponseShape shape) {
    static BenchmarkQuery prepare(String query) throws Exception {
        var schema = new TestCaseLoader().loadSchemaFromClasspath("schemas/benchmark_heavy_query/schema.yaml");
        var normalizer = OperationNormalizer.builder(schema.supergraphSchema())
            .inlineFragments(true).deduplicateFields(true).sortSelections(false).build();
        var shape = ResponseShape.compile(schema.supergraphSchema(), normalizer.normalize(Parser.parse(query))
            .getDefinitionsOfType(OperationDefinition.class).get(0));
        var plan = new OperationPlanner(schema.graph()).plan(Operation.parse(query, normalizer));
        return new BenchmarkQuery(plan, shape);
    }
}
