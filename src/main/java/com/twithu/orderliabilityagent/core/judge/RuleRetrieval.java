package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.core.judge.rag.RerankPostProcessor;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class RuleRetrieval {
    private final PgVectorStore pgVectorStore;

    public RuleRetrieval(PgVectorStore pgVectorStore) {
        this.pgVectorStore = pgVectorStore;
    }

    public List<Document> retrieveRules(String query, String dimension) {
        SearchRequest.Builder builder = SearchRequest.builder()
                .query(query)
                .topK(5)
                .similarityThreshold(0.60);
        if (dimension != null && !dimension.isEmpty()) {
            builder.filterExpression(new FilterExpressionBuilder().eq("dimension", dimension).build());
        }
        List<Document> docs = pgVectorStore.similaritySearch(builder.build());
        return new RerankPostProcessor(3, 0.7).process(new Query(query), docs);
    }
}
