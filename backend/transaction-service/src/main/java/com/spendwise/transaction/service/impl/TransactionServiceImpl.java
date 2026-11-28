package com.spendwise.transaction.service.impl;

import com.spendwise.transaction.client.CategoryClient;
import com.spendwise.transaction.dto.CategoryDto;
import com.spendwise.transaction.dto.TransactionRequest;
import com.spendwise.transaction.dto.TransactionResponse;
import com.spendwise.transaction.entity.Transaction;
import com.spendwise.transaction.entity.TransactionType;
import com.spendwise.transaction.repository.TransactionRepository;
import com.spendwise.transaction.service.TransactionService;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
@Transactional
public class TransactionServiceImpl implements TransactionService {

    private static final Logger log = LoggerFactory.getLogger(TransactionServiceImpl.class);

    private final TransactionRepository transactionRepository;
    private final CategoryClient categoryClient;
    private final com.spendwise.transaction.service.NotificationService notificationService;

    public TransactionServiceImpl(
            TransactionRepository transactionRepository,
            CategoryClient categoryClient,
            com.spendwise.transaction.service.NotificationService notificationService) {
        this.transactionRepository = transactionRepository;
        this.categoryClient = categoryClient;
        this.notificationService = notificationService;
    }

    @Override
    public TransactionResponse createTransaction(Long userId, TransactionRequest request) {
        Transaction transaction = new Transaction();
        transaction.setUserId(userId);
        transaction.setCategoryId(request.getCategoryId());
        transaction.setTitle(request.getTitle());
        transaction.setDescription(request.getDescription());
        transaction.setAmount(request.getAmount());
        transaction.setType(request.getType() != null ? request.getType() : TransactionType.EXPENSE);
        transaction.setPaymentMethod((request.getPaymentMethod() != null && !request.getPaymentMethod().isBlank())
                ? request.getPaymentMethod().trim() : "CARD");
        transaction.setTransactionDate(request.getTransactionDate() != null ? request.getTransactionDate() : LocalDate.now());
        transaction.setReceiptUrl(request.getReceiptUrl());

        Transaction saved = transactionRepository.save(transaction);
        log.info("Transaction created: id={}, type={}, amount={}, userId={}", saved.getId(), saved.getType(), saved.getAmount(), userId);

        // Event integration: Trigger asynchronous notification & email dispatch after DB commit
        dispatchNotificationAfterCommit(saved);

        return mapToResponse(saved, null);
    }

    private void dispatchNotificationAfterCommit(Transaction saved) {
        Runnable task = () -> {
            try {
                if (saved.getType() == TransactionType.EXPENSE) {
                    notificationService.processExpenseCreated(saved);
                } else if (saved.getType() == TransactionType.INCOME) {
                    notificationService.processIncomeCreated(saved);
                }
            } catch (Exception e) {
                log.warn("Non-fatal notification dispatch error for transactionId={}: {}", saved.getId(), e.getMessage());
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    @Override
    @Transactional(readOnly = true)
    public TransactionResponse getTransactionById(Long userId, Long transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transaction not found with id: " + transactionId));

        if (!transaction.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unauthorized access to transaction");
        }

        return mapToResponse(transaction, null);
    }

    @Override
    @Transactional(readOnly = true)
    public List<TransactionResponse> getTransactions(Long userId, TransactionType type, Long categoryId, LocalDate startDate, LocalDate endDate) {
        Specification<Transaction> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (type != null) {
                predicates.add(cb.equal(root.get("type"), type));
            }
            if (categoryId != null) {
                predicates.add(cb.equal(root.get("categoryId"), categoryId));
            }
            if (startDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("transactionDate"), startDate));
            }
            if (endDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("transactionDate"), endDate));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Sort sort = Sort.by(Sort.Order.desc("transactionDate"), Sort.Order.desc("createdAt"));
        List<Transaction> transactions = transactionRepository.findAll(spec, sort);
        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);

        return transactions.stream()
                .map(t -> mapToResponse(t, categoryMap))
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public Page<TransactionResponse> getTransactionsPaged(Long userId, TransactionType type, Long categoryId, LocalDate startDate, LocalDate endDate, Pageable pageable) {
        Specification<Transaction> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (type != null) {
                predicates.add(cb.equal(root.get("type"), type));
            }
            if (categoryId != null) {
                predicates.add(cb.equal(root.get("categoryId"), categoryId));
            }
            if (startDate != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("transactionDate"), startDate));
            }
            if (endDate != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("transactionDate"), endDate));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        Page<Transaction> page = transactionRepository.findAll(spec, pageable);
        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);

        return page.map(t -> mapToResponse(t, categoryMap));
    }

    @Override
    public TransactionResponse updateTransaction(Long userId, Long transactionId, TransactionRequest request) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transaction not found with id: " + transactionId));

        if (!transaction.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unauthorized access to transaction");
        }

        transaction.setTitle(request.getTitle());
        if (request.getDescription() != null) {
            transaction.setDescription(request.getDescription());
        }
        transaction.setAmount(request.getAmount());
        if (request.getType() != null) {
            transaction.setType(request.getType());
        }
        if (request.getCategoryId() != null) {
            transaction.setCategoryId(request.getCategoryId());
        }
        if (request.getPaymentMethod() != null && !request.getPaymentMethod().isBlank()) {
            transaction.setPaymentMethod(request.getPaymentMethod().trim());
        }
        if (request.getTransactionDate() != null) {
            transaction.setTransactionDate(request.getTransactionDate());
        }
        if (request.getReceiptUrl() != null) {
            transaction.setReceiptUrl(request.getReceiptUrl());
        }

        Transaction updated = transactionRepository.save(transaction);
        log.info("Transaction updated: id={}, userId={}", updated.getId(), userId);
        return mapToResponse(updated, null);
    }

    @Override
    public void deleteTransaction(Long userId, Long transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transaction not found with id: " + transactionId));

        if (!transaction.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unauthorized access to transaction");
        }

        transactionRepository.delete(transaction);
        log.info("Transaction deleted: id={}, userId={}", transactionId, userId);
    }

    @Override
    @Transactional(readOnly = true)
    public BigDecimal getTotalAmountByType(Long userId, TransactionType type) {
        return transactionRepository.sumAmountByUserIdAndType(userId, type);
    }

    @Override
    @Transactional(readOnly = true)
    public BigDecimal getMonthlyAmountByType(Long userId, TransactionType type, int year, int month) {
        YearMonth ym = YearMonth.of(year, month);
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();
        return transactionRepository.sumAmountByUserIdAndTypeAndDateRange(userId, type, start, end);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, Object> getExpenseSummary(Long userId) {
        BigDecimal totalAllTime = transactionRepository.sumAmountByUserIdAndType(userId, TransactionType.EXPENSE);
        YearMonth now = YearMonth.now();
        BigDecimal currentMonth = transactionRepository.sumAmountByUserIdAndTypeAndDateRange(
                userId, TransactionType.EXPENSE, now.atDay(1), now.atEndOfMonth());
        long totalCount = transactionRepository.countByUserIdAndType(userId, TransactionType.EXPENSE);

        Map<Long, CategoryDto> categoryMap = fetchCategoryMap(userId);
        Map<String, BigDecimal> spendByCategory = new HashMap<>();
        for (Object[] row : transactionRepository.getCategoryWiseSums(userId, TransactionType.EXPENSE)) {
            Long catId = (Long) row[0];
            BigDecimal sum = (BigDecimal) row[1];
            String catName = "Uncategorized";
            if (catId != null) {
                CategoryDto cat = categoryMap.get(catId);
                catName = (cat != null && cat.getName() != null) ? cat.getName() : "Category " + catId;
            }
            spendByCategory.merge(catName, sum != null ? sum : BigDecimal.ZERO, BigDecimal::add);
        }

        Map<String, Object> summary = new HashMap<>();
        summary.put("totalAmount", totalAllTime != null ? totalAllTime : BigDecimal.ZERO);
        summary.put("totalSpendAllTime", totalAllTime != null ? totalAllTime : BigDecimal.ZERO);
        summary.put("currentMonthAmount", currentMonth != null ? currentMonth : BigDecimal.ZERO);
        summary.put("totalSpendCurrentMonth", currentMonth != null ? currentMonth : BigDecimal.ZERO);
        summary.put("totalCount", totalCount);
        summary.put("totalTransactions", totalCount);
        summary.put("spendByCategory", spendByCategory);
        return summary;
    }

    private Map<Long, CategoryDto> fetchCategoryMap(Long userId) {
        Map<Long, CategoryDto> map = new HashMap<>();
        if (userId == null || userId <= 0) {
            return map;
        }
        try {
            List<CategoryDto> categories = categoryClient.getAllCategories(userId);
            if (categories != null) {
                for (CategoryDto c : categories) {
                    if (c != null && c.getId() != null) {
                        map.put(c.getId(), c);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Could not batch-fetch categories for userId {}: {}", userId, e.getMessage());
        }
        return map;
    }

    private TransactionResponse mapToResponse(Transaction t, Map<Long, CategoryDto> categoryMap) {
        TransactionResponse res = new TransactionResponse();
        res.setId(t.getId());
        res.setUserId(t.getUserId());
        res.setCategoryId(t.getCategoryId());
        res.setTitle(t.getTitle());
        res.setDescription(t.getDescription());
        res.setAmount(t.getAmount());
        res.setType(t.getType());
        res.setPaymentMethod(t.getPaymentMethod());
        res.setTransactionDate(t.getTransactionDate());
        res.setReceiptUrl(t.getReceiptUrl());
        res.setCreatedAt(t.getCreatedAt());
        res.setUpdatedAt(t.getUpdatedAt());

        // Fetch category details if categoryId is present
        if (t.getCategoryId() != null && t.getCategoryId() > 0) {
            CategoryDto category = categoryMap != null ? categoryMap.get(t.getCategoryId()) : null;
            if (category == null) {
                try {
                    category = categoryClient.getCategoryById(t.getCategoryId(), t.getUserId());
                } catch (Exception e) {
                    log.warn("Could not fetch category details for categoryId {}: {}", t.getCategoryId(), e.getMessage());
                }
            }
            res.setCategory(category);
        }

        return res;
    }
}
