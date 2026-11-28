package com.spendwise.expense.client;

import com.spendwise.expense.dto.CategoryDto;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;

@FeignClient(name = "category-service")
public interface CategoryClient {

    @GetMapping("/api/categories/{id}")
    CategoryDto getCategoryById(
            @PathVariable("id") Long id,
            @RequestHeader("X-Authenticated-User-Id") Long userId
    );

    @GetMapping("/api/categories")
    List<CategoryDto> getAllCategories(
            @RequestHeader("X-Authenticated-User-Id") Long userId
    );
}
