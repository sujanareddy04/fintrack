package com.spendwise.expense.service;

import com.spendwise.expense.client.CategoryClient;
import com.spendwise.expense.dto.CategoryDto;
import com.spendwise.expense.dto.ExpenseRequest;
import com.spendwise.expense.dto.ExpenseResponse;
import com.spendwise.expense.dto.ExpenseSummaryDto;
import com.spendwise.expense.entity.Expense;
import com.spendwise.expense.repository.ExpenseRepository;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class ExpenseService {

    private static final Logger log = LoggerFactory.getLogger(ExpenseService.class);

    private final ExpenseRepository expenseRepository;
    private final CategoryClient categoryClient;

    public ExpenseService(ExpenseRepository expenseRepository, CategoryClient categoryClient) {
        this.expenseRepository = expenseRepository;
        this.categoryClient = categoryClient;
    }

    private Specification<Expense> buildFilterSpec(Long userId, LocalDate startDate, LocalDate endDate, Long categoryId) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (categoryId != null) {
                predicates.add(cb.equal(root.get("categoryId"), categoryId));
            }
            if (startDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("expenseDate"), startDate));
            }
            if (endDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("expenseDate"), endDate));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    public Page<ExpenseResponse> getExpensesPaginated(Long userId, LocalDate startDate, LocalDate endDate, Long categoryId, Pageable pageable) {
        Page<Expense> page = expenseRepository.findAll(buildFilterSpec(userId, startDate, endDate, categoryId), pageable);
        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);
        return page.map(exp -> mapToResponseWithCategory(exp, categoryMap));
    }

    public List<ExpenseResponse> getAllExpenses(Long userId, LocalDate startDate, LocalDate endDate, Long categoryId) {
        Sort sort = Sort.by(Sort.Order.desc("expenseDate"), Sort.Order.desc("createdAt"));
        List<Expense> list = expenseRepository.findAll(buildFilterSpec(userId, startDate, endDate, categoryId), sort);
        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);
        return list.stream()
                .map(exp -> mapToResponseWithCategory(exp, categoryMap))
                .collect(Collectors.toList());
    }

    public ExpenseResponse getExpenseById(Long id, Long userId) {
        Expense expense = expenseRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found with id: " + id));

        if (userId == null || !expense.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to requested expense");
        }

        return mapToResponseWithCategory(expense, null);
    }

    public ExpenseResponse createExpense(ExpenseRequest request, Long userId) {
        if (userId == null || userId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User ID is required");
        }

        String paymentMethod = (request.getPaymentMethod() != null && !request.getPaymentMethod().isBlank())
                ? request.getPaymentMethod().trim()
                : "CARD";

        Expense expense = Expense.builder()
                .title(request.getTitle().trim())
                .description(request.getDescription())
                .amount(request.getAmount())
                .categoryId(request.getCategoryId())
                .userId(userId)
                .expenseDate(request.getExpenseDate())
                .paymentMethod(paymentMethod)
                .receiptUrl(request.getReceiptUrl())
                .build();

        Expense saved = expenseRepository.save(expense);
        return mapToResponseWithCategory(saved, null);
    }

    public ExpenseResponse updateExpense(Long id, ExpenseRequest request, Long userId) {
        Expense expense = expenseRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found"));

        if (userId == null || !expense.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to update this expense");
        }

        expense.setTitle(request.getTitle().trim());
        if (request.getDescription() != null) expense.setDescription(request.getDescription());
        expense.setAmount(request.getAmount());
        expense.setCategoryId(request.getCategoryId());
        expense.setExpenseDate(request.getExpenseDate());
        if (request.getPaymentMethod() != null && !request.getPaymentMethod().isBlank()) {
            expense.setPaymentMethod(request.getPaymentMethod().trim());
        }
        if (request.getReceiptUrl() != null) expense.setReceiptUrl(request.getReceiptUrl());

        Expense updated = expenseRepository.save(expense);
        return mapToResponseWithCategory(updated, null);
    }

    public void deleteExpense(Long id, Long userId) {
        Expense expense = expenseRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found"));

        if (userId == null || !expense.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to delete this expense");
        }

        expenseRepository.delete(expense);
    }

    public ExpenseSummaryDto getSummary(Long userId) {
        BigDecimal totalAllTime = expenseRepository.sumTotalByUserId(userId);

        YearMonth currentMonth = YearMonth.now();
        LocalDate startOfMonth = currentMonth.atDay(1);
        LocalDate endOfMonth = currentMonth.atEndOfMonth();
        BigDecimal totalCurrentMonth = expenseRepository.sumByUserIdAndDateRange(userId, startOfMonth, endOfMonth);

        long count = expenseRepository.countByUserId(userId);
        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);

        Map<String, BigDecimal> spendByCategory = new HashMap<>();
        List<Object[]> categorySums = expenseRepository.sumGroupedByCategory(userId);
        for (Object[] row : categorySums) {
            Long catId = (Long) row[0];
            BigDecimal sum = (BigDecimal) row[1];
            String categoryName = "Category " + catId;
            CategoryDto cat = catId != null ? categoryMap.get(catId) : null;
            if (cat == null && catId != null) {
                try {
                    cat = categoryClient.getCategoryById(catId, userId);
                } catch (Exception e) {
                    log.warn("Unable to fetch category info via Feign for id: {}", catId);
                }
            }
            if (cat != null && cat.getName() != null) {
                categoryName = cat.getName();
            }
            spendByCategory.merge(categoryName, sum, BigDecimal::add);
        }

        return ExpenseSummaryDto.builder()
                .totalSpendAllTime(totalAllTime != null ? totalAllTime : BigDecimal.ZERO)
                .totalSpendCurrentMonth(totalCurrentMonth != null ? totalCurrentMonth : BigDecimal.ZERO)
                .totalTransactions(count)
                .spendByCategory(spendByCategory)
                .build();
    }

    private Map<Long, CategoryDto> fetchCategoryMap(Long userId) {
        Map<Long, CategoryDto> map = new HashMap<>();
        if (userId == null || userId <= 0) {
            return map;
        }
        try {
            List<CategoryDto> categories = categoryClient.getAllCategories(userId);
            if (categories != null) {
                for (CategoryDto cat : categories) {
                    if (cat != null && cat.getId() != null) {
                        map.put(cat.getId(), cat);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Unable to batch-fetch categories via Feign for userId {}: {}", userId, e.getMessage());
        }
        return map;
    }

    private ExpenseResponse mapToResponseWithCategory(Expense expense, Map<Long, CategoryDto> categoryMap) {
        CategoryDto categoryDto = null;
        if (expense.getCategoryId() != null) {
            if (categoryMap != null) {
                categoryDto = categoryMap.get(expense.getCategoryId());
            }
            if (categoryDto == null) {
                try {
                    categoryDto = categoryClient.getCategoryById(expense.getCategoryId(), expense.getUserId());
                } catch (Exception e) {
                    log.warn("Feign client call to Category Service failed for categoryId: {}", expense.getCategoryId());
                }
            }
        }
        if (categoryDto == null && expense.getCategoryId() != null) {
            categoryDto = CategoryDto.builder()
                    .id(expense.getCategoryId())
                    .name("Category " + expense.getCategoryId())
                    .colorCode("#6366f1")
                    .icon("tag")
                    .build();
        }

        return ExpenseResponse.builder()
                .id(expense.getId())
                .title(expense.getTitle())
                .description(expense.getDescription())
                .amount(expense.getAmount())
                .categoryId(expense.getCategoryId())
                .category(categoryDto)
                .userId(expense.getUserId())
                .expenseDate(expense.getExpenseDate())
                .paymentMethod(expense.getPaymentMethod())
                .receiptUrl(expense.getReceiptUrl())
                .createdAt(expense.getCreatedAt())
                .build();
    }
}
