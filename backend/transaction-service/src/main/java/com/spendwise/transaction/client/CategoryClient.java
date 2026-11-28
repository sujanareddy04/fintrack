package com.spendwise.transaction.client;

import com.spendwise.transaction.dto.CategoryDto;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;

@FeignClient(name = "category-service", fallback = CategoryClientFallback.class)
public interface CategoryClient {

    @GetMapping("/api/categories/{id}")
    CategoryDto getCategoryById(
            @PathVariable("id") Long id,
            @RequestHeader("X-Authenticated-User-Id") Long userId);

    @GetMapping("/api/categories")
    List<CategoryDto> getAllCategories(
            @RequestHeader("X-Authenticated-User-Id") Long userId);
}
