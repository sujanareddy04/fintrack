package com.spendwise.transaction.client;

import com.spendwise.transaction.dto.CategoryDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

@Component
public class CategoryClientFallback implements CategoryClient {

    private static final Logger log = LoggerFactory.getLogger(CategoryClientFallback.class);

    @Override
    public CategoryDto getCategoryById(Long id, Long userId) {
        log.warn("Resilience fallback invoked: Category Service unreachable for id={}", id);
        CategoryDto fallback = new CategoryDto();
        fallback.setId(id);
        fallback.setName("Uncategorized");
        fallback.setDescription("Fallback category when service is offline");
        return fallback;
    }

    @Override
    public List<CategoryDto> getAllCategories(Long userId) {
        log.warn("Resilience fallback invoked: Category Service unreachable for getAllCategories");
        return Collections.emptyList();
    }
}
