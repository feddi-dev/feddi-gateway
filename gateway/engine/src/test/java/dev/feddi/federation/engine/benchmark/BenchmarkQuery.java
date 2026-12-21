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
    /** The exact query sent by the benchmark (k6/k6.js). */
    static final String HEAVY_QUERY = """
        fragment User on User {
          id
          username
          name
        }

        fragment Review on Review {
          id
          body
        }

        fragment Product on Product {
          inStock
          name
          price
          shippingEstimate
          upc
          weight
        }

        query TestQuery {
          users {
            ...User
            reviews {
              ...Review
              product {
                ...Product
                reviews {
                  ...Review
                  author {
                    ...User
                    reviews {
                      ...Review
                      product {
                        ...Product
                      }
                    }
                  }
                }
              }
            }
          }
          topProducts {
            ...Product
            reviews {
              ...Review
              author {
                ...User
                reviews {
                  ...Review
                  product {
                    ...Product
                  }
                }
              }
            }
          }
        }
        """;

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
