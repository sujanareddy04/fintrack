package com.spendwise.expense.controller;

import com.spendwise.expense.dto.ExpenseRequest;
import com.spendwise.expense.dto.ExpenseResponse;
import com.spendwise.expense.dto.ExpenseSummaryDto;
import com.spendwise.expense.service.ExpenseService;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/expenses")
public class ExpenseController {

    private final ExpenseService expenseService;

    public ExpenseController(ExpenseService expenseService) {
        this.expenseService = expenseService;
    }

    private void validateUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User authentication required");
        }
    }

    @GetMapping
    public ResponseEntity<?> getExpenses(
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false, defaultValue = "10") Integer size,
            @RequestParam(value = "startDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(value = "endDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            @RequestParam(value = "categoryId", required = false) Long categoryId
    ) {
        validateUser(userId);
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "startDate must not be after endDate");
        }

        if (page != null) {
            if (page < 0 || size == null || size <= 0 || size > 100) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid pagination parameters (page >= 0, 1 <= size <= 100)");
            }
            Pageable pageable = PageRequest.of(page, size);
            Page<ExpenseResponse> response = expenseService.getExpensesPaginated(userId, startDate, endDate, categoryId, pageable);
            return ResponseEntity.ok(response);
        }

        List<ExpenseResponse> response = expenseService.getAllExpenses(userId, startDate, endDate, categoryId);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/{id}")
    public ResponseEntity<ExpenseResponse> getExpenseById(
            @PathVariable Long id,
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId
    ) {
        validateUser(userId);
        return ResponseEntity.ok(expenseService.getExpenseById(id, userId));
    }

    @PostMapping
    public ResponseEntity<ExpenseResponse> createExpense(
            @Valid @RequestBody ExpenseRequest request,
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId
    ) {
        validateUser(userId);
        ExpenseResponse response = expenseService.createExpense(request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PutMapping("/{id}")
    public ResponseEntity<ExpenseResponse> updateExpense(
            @PathVariable Long id,
            @Valid @RequestBody ExpenseRequest request,
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId
    ) {
        validateUser(userId);
        ExpenseResponse response = expenseService.updateExpense(id, request, userId);
        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteExpense(
            @PathVariable Long id,
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId
    ) {
        validateUser(userId);
        expenseService.deleteExpense(id, userId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/summary")
    public ResponseEntity<ExpenseSummaryDto> getSummary(
            @RequestHeader(value = "X-Authenticated-User-Id", required = false) Long userId
    ) {
        validateUser(userId);
        return ResponseEntity.ok(expenseService.getSummary(userId));
    }
}
