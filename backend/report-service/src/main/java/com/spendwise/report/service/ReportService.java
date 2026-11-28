package com.spendwise.report.service;

import com.spendwise.report.client.ExpenseClient;
import com.spendwise.report.dto.*;
import com.spendwise.report.entity.BudgetAlert;
import com.spendwise.report.repository.BudgetAlertRepository;
import com.spendwise.report.repository.MonthlySummaryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private final ExpenseClient expenseClient;
    private final MonthlySummaryRepository monthlySummaryRepository;
    private final BudgetAlertRepository budgetAlertRepository;

    public ReportService(ExpenseClient expenseClient, MonthlySummaryRepository monthlySummaryRepository, BudgetAlertRepository budgetAlertRepository) {
        this.expenseClient = expenseClient;
        this.monthlySummaryRepository = monthlySummaryRepository;
        this.budgetAlertRepository = budgetAlertRepository;
    }

    public DashboardReportDto getDashboardReport(Long userId) {
        List<ExpenseDto> allTransactions = fetchExpensesForUser(userId, null, null, null);

        // Separate Income and Expenses
        List<ExpenseDto> expenses = allTransactions.stream()
                .filter(t -> !"INCOME".equalsIgnoreCase(t.getType()))
                .collect(Collectors.toList());

        List<ExpenseDto> incomeList = allTransactions.stream()
                .filter(t -> "INCOME".equalsIgnoreCase(t.getType()))
                .collect(Collectors.toList());

        BigDecimal totalSpendAllTime = sumAmounts(expenses);

        BigDecimal totalIncomeAllTime = sumAmounts(incomeList);

        YearMonth currentYearMonth = YearMonth.now();
        YearMonth prevYearMonth = currentYearMonth.minusMonths(1);

        List<ExpenseDto> currentMonthExpenses = expenses.stream()
                .filter(e -> e.getExpenseDate() != null && YearMonth.from(e.getExpenseDate()).equals(currentYearMonth))
                .collect(Collectors.toList());

        List<ExpenseDto> prevMonthExpenses = expenses.stream()
                .filter(e -> e.getExpenseDate() != null && YearMonth.from(e.getExpenseDate()).equals(prevYearMonth))
                .collect(Collectors.toList());

        List<ExpenseDto> currentMonthIncomeList = incomeList.stream()
                .filter(e -> e.getExpenseDate() != null && YearMonth.from(e.getExpenseDate()).equals(currentYearMonth))
                .collect(Collectors.toList());

        BigDecimal currentMonthSpend = sumAmounts(currentMonthExpenses);

        BigDecimal prevMonthSpend = sumAmounts(prevMonthExpenses);

        BigDecimal currentMonthIncome = sumAmounts(currentMonthIncomeList);

        // Calculate Savings & Savings Rate
        BigDecimal totalSavings = totalIncomeAllTime.subtract(totalSpendAllTime);
        BigDecimal currentMonthSavings = currentMonthIncome.subtract(currentMonthSpend);

        Double savingsRate = 0.0;
        if (currentMonthIncome.compareTo(BigDecimal.ZERO) > 0) {
            savingsRate = currentMonthSavings.divide(currentMonthIncome, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100))
                    .doubleValue();
        } else if (totalIncomeAllTime.compareTo(BigDecimal.ZERO) > 0) {
            savingsRate = totalSavings.divide(totalIncomeAllTime, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100))
                    .doubleValue();
        }

        Double momChange = 0.0;
        if (prevMonthSpend.compareTo(BigDecimal.ZERO) > 0) {
            momChange = currentMonthSpend.subtract(prevMonthSpend)
                    .divide(prevMonthSpend, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100))
                    .doubleValue();
        }

        int daysInMonth = LocalDate.now().getDayOfMonth();
        BigDecimal avgDailySpend = daysInMonth > 0
                ? currentMonthSpend.divide(BigDecimal.valueOf(daysInMonth), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        List<CategoryBreakdownDto> categoryBreakdowns = calculateCategoryBreakdown(expenses);
        List<CategoryBreakdownDto> currentMonthCategoryBreakdowns = calculateCategoryBreakdown(currentMonthExpenses);
        List<MonthlyTrendDto> monthlyTrends = calculateMonthlyTrends(expenses);
        List<MonthlyTrendDto> incomeTrends = calculateMonthlyTrends(incomeList);
        List<MonthlyTrendDto> savingsTrends = calculateSavingsTrends(incomeList, expenses);

        String topCatName = "None";
        BigDecimal topCatAmount = BigDecimal.ZERO;
        if (!currentMonthCategoryBreakdowns.isEmpty()) {
            CategoryBreakdownDto top = currentMonthCategoryBreakdowns.get(0);
            topCatName = top.getCategoryName();
            topCatAmount = top.getTotalAmount();
        } else if (!categoryBreakdowns.isEmpty()) {
            CategoryBreakdownDto top = categoryBreakdowns.get(0);
            topCatName = top.getCategoryName();
            topCatAmount = top.getTotalAmount();
        }

        DashboardReportDto report = new DashboardReportDto();
        report.setTotalSpendAllTime(totalSpendAllTime);
        report.setCurrentMonthSpend(currentMonthSpend);
        report.setPreviousMonthSpend(prevMonthSpend);
        report.setMonthOverMonthChangePercentage(momChange);
        report.setTotalTransactions(allTransactions.size());
        report.setAverageDailySpend(avgDailySpend);
        report.setTopSpendingCategory(topCatName);
        report.setTopSpendingCategoryAmount(topCatAmount);
        report.setCategoryBreakdowns(categoryBreakdowns);
        report.setCurrentMonthCategoryBreakdowns(currentMonthCategoryBreakdowns);
        report.setMonthlyTrends(monthlyTrends);

        report.setTotalIncomeAllTime(totalIncomeAllTime);
        report.setCurrentMonthIncome(currentMonthIncome);
        report.setTotalSavings(totalSavings);
        report.setCurrentMonthSavings(currentMonthSavings);
        report.setSavingsRate(savingsRate);
        report.setIncomeTrends(incomeTrends);
        report.setSavingsTrends(savingsTrends);

        return report;
    }

    public List<CategoryBreakdownDto> getCategoryBreakdown(Long userId) {
        return getCategoryBreakdown(userId, null);
    }

    public List<CategoryBreakdownDto> getCategoryBreakdown(Long userId, String yearMonthStr) {
        YearMonth targetYm = null;
        String startDate = null;
        String endDate = null;

        if (yearMonthStr != null && !yearMonthStr.trim().isEmpty()) {
            try {
                targetYm = YearMonth.parse(yearMonthStr.trim());
                startDate = targetYm.atDay(1).toString();
                endDate = targetYm.atEndOfMonth().toString();
            } catch (DateTimeParseException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid yearMonth format. Expected YYYY-MM");
            }
        }

        List<ExpenseDto> transactions = fetchExpensesForUser(userId, "EXPENSE", startDate, endDate);
        YearMonth finalTargetYm = targetYm;
        List<ExpenseDto> expenses = transactions.stream()
                .filter(t -> !"INCOME".equalsIgnoreCase(t.getType()))
                .filter(e -> finalTargetYm == null || (e.getExpenseDate() != null && YearMonth.from(e.getExpenseDate()).equals(finalTargetYm)))
                .collect(Collectors.toList());

        return calculateCategoryBreakdown(expenses);
    }

    public List<MonthlyTrendDto> getMonthlyTrends(Long userId) {
        List<ExpenseDto> transactions = fetchExpensesForUser(userId, "EXPENSE", null, null);
        List<ExpenseDto> expenses = transactions.stream()
                .filter(t -> !"INCOME".equalsIgnoreCase(t.getType()))
                .collect(Collectors.toList());
        return calculateMonthlyTrends(expenses);
    }

    public List<BudgetAlert> getBudgetAlerts(Long userId) {
        List<CategoryBreakdownDto> breakdowns = getCategoryBreakdown(userId, YearMonth.now().toString());
        List<BudgetAlert> alerts = new ArrayList<>();

        for (CategoryBreakdownDto b : breakdowns) {
            BigDecimal limit = b.getBudgetLimit();
            BigDecimal spent = b.getTotalAmount();

            if (limit != null && limit.compareTo(BigDecimal.ZERO) > 0) {
                if (b.isOverBudget()) {
                    alerts.add(BudgetAlert.builder()
                            .userId(userId)
                            .alertType("CRITICAL")
                            .title("Budget Exceeded: " + b.getCategoryName())
                            .message(String.format("You have exceeded your budget for %s by ₹%.2f (%.1f%% used).",
                                    b.getCategoryName(),
                                    spent.subtract(limit).doubleValue(),
                                    b.getPercentage()))
                            .build());
                } else if (b.getPercentage() >= 80.0) {
                    alerts.add(BudgetAlert.builder()
                            .userId(userId)
                            .alertType("WARNING")
                            .title("Approaching Budget: " + b.getCategoryName())
                            .message(String.format("You have used %.1f%% of your %s budget (₹%.2f remaining).",
                                    b.getPercentage(),
                                    b.getCategoryName(),
                                    limit.subtract(spent).doubleValue()))
                            .build());
                }
            }
        }
        return alerts;
    }

    private List<ExpenseDto> fetchExpensesForUser(Long userId, String type, String startDate, String endDate) {
        try {
            List<ExpenseDto> result = expenseClient.getAllExpenses(userId, type, startDate, endDate);
            return result != null ? result : Collections.emptyList();
        } catch (Exception e) {
            log.error("Failed to fetch transactions from transaction-service for userId={}: {}", userId, e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unable to retrieve transactions from transaction-service", e);
        }
    }

    private BigDecimal sumAmounts(List<ExpenseDto> items) {
        if (items == null || items.isEmpty()) {
            return BigDecimal.ZERO;
        }
        return items.stream()
                .map(ExpenseDto::getAmount)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private List<CategoryBreakdownDto> calculateCategoryBreakdown(List<ExpenseDto> expenses) {
        if (expenses.isEmpty()) {
            return Collections.emptyList();
        }

        BigDecimal totalSpend = sumAmounts(expenses);

        Map<Long, List<ExpenseDto>> byCategory = expenses.stream()
                .collect(Collectors.groupingBy(e -> e.getCategoryId() != null ? e.getCategoryId() : -1L));

        List<CategoryBreakdownDto> list = new ArrayList<>();

        for (Map.Entry<Long, List<ExpenseDto>> entry : byCategory.entrySet()) {
            Long rawCatId = entry.getKey();
            Long catId = rawCatId != -1L ? rawCatId : null;
            List<ExpenseDto> catExpenses = entry.getValue();

            BigDecimal catTotal = sumAmounts(catExpenses);

            String catName = catId == null ? "Uncategorized" : "Unknown";
            String colorCode = "#64748b";
            String icon = null;
            BigDecimal budgetLimit = BigDecimal.ZERO;

            CategoryDto cat = catExpenses.stream()
                    .map(ExpenseDto::getCategory)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            if (cat != null) {
                if (cat.getName() != null && !cat.getName().isBlank()) {
                    catName = cat.getName();
                }
                colorCode = cat.getColorCode() != null ? cat.getColorCode() : "#64748b";
                icon = cat.getIcon();
                budgetLimit = cat.getBudgetLimit() != null ? cat.getBudgetLimit() : BigDecimal.ZERO;
            }

            // Calculate percentage based on budget limit if defined, otherwise based on total spend
            double percentage = 0.0;
            if (budgetLimit.compareTo(BigDecimal.ZERO) > 0) {
                percentage = catTotal.divide(budgetLimit, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100)).doubleValue();
            } else if (totalSpend.compareTo(BigDecimal.ZERO) > 0) {
                percentage = catTotal.divide(totalSpend, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100)).doubleValue();
            }

            boolean overBudget = budgetLimit.compareTo(BigDecimal.ZERO) > 0 && catTotal.compareTo(budgetLimit) > 0;

            list.add(CategoryBreakdownDto.builder()
                    .categoryId(catId)
                    .categoryName(catName)
                    .colorCode(colorCode)
                    .icon(icon)
                    .totalAmount(catTotal)
                    .percentage(percentage)
                    .budgetLimit(budgetLimit)
                    .overBudget(overBudget)
                    .transactionCount(catExpenses.size())
                    .build());
        }

        list.sort((a, b) -> b.getTotalAmount().compareTo(a.getTotalAmount()));
        return list;
    }

    private List<MonthlyTrendDto> calculateMonthlyTrends(List<ExpenseDto> expenses) {
        if (expenses.isEmpty()) {
            return Collections.emptyList();
        }

        DateTimeFormatter ymFormatter = DateTimeFormatter.ofPattern("yyyy-MM");
        DateTimeFormatter monthNameFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

        Map<String, List<ExpenseDto>> byMonth = expenses.stream()
                .filter(e -> e.getExpenseDate() != null)
                .collect(Collectors.groupingBy(e -> e.getExpenseDate().format(ymFormatter)));

        List<MonthlyTrendDto> trends = new ArrayList<>();

        for (Map.Entry<String, List<ExpenseDto>> entry : byMonth.entrySet()) {
            String yearMonthStr = entry.getKey();
            List<ExpenseDto> monthExpenses = entry.getValue();

            BigDecimal total = sumAmounts(monthExpenses);
            BigDecimal avgAmount = monthExpenses.isEmpty()
                    ? BigDecimal.ZERO
                    : total.divide(BigDecimal.valueOf(monthExpenses.size()), 2, RoundingMode.HALF_UP);

            YearMonth ym = YearMonth.parse(yearMonthStr);
            String displayMonth = ym.format(monthNameFormatter);

            trends.add(MonthlyTrendDto.builder()
                    .yearMonth(yearMonthStr)
                    .month(displayMonth)
                    .totalSpent(total)
                    .transactionCount(monthExpenses.size())
                    .averageTransactionAmount(avgAmount)
                    .build());
        }

        trends.sort(Comparator.comparing(MonthlyTrendDto::getYearMonth));
        return trends;
    }

    private List<MonthlyTrendDto> calculateSavingsTrends(List<ExpenseDto> incomeList, List<ExpenseDto> expenses) {
        if (incomeList.isEmpty() && expenses.isEmpty()) {
            return Collections.emptyList();
        }

        DateTimeFormatter ymFormatter = DateTimeFormatter.ofPattern("yyyy-MM");
        DateTimeFormatter monthNameFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

        Map<String, List<ExpenseDto>> incomeByMonth = incomeList.stream()
                .filter(e -> e.getExpenseDate() != null)
                .collect(Collectors.groupingBy(e -> e.getExpenseDate().format(ymFormatter)));

        Map<String, List<ExpenseDto>> expensesByMonth = expenses.stream()
                .filter(e -> e.getExpenseDate() != null)
                .collect(Collectors.groupingBy(e -> e.getExpenseDate().format(ymFormatter)));

        Set<String> months = new TreeSet<>();
        months.addAll(incomeByMonth.keySet());
        months.addAll(expensesByMonth.keySet());

        List<MonthlyTrendDto> savingsTrends = new ArrayList<>();
        for (String yearMonthStr : months) {
            List<ExpenseDto> monthIncome = incomeByMonth.getOrDefault(yearMonthStr, Collections.emptyList());
            List<ExpenseDto> monthExpenses = expensesByMonth.getOrDefault(yearMonthStr, Collections.emptyList());
            BigDecimal netSavings = sumAmounts(monthIncome).subtract(sumAmounts(monthExpenses));
            int txCount = monthIncome.size() + monthExpenses.size();
            BigDecimal avgAmount = txCount > 0
                    ? netSavings.divide(BigDecimal.valueOf(txCount), 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            YearMonth ym = YearMonth.parse(yearMonthStr);

            savingsTrends.add(MonthlyTrendDto.builder()
                    .yearMonth(yearMonthStr)
                    .month(ym.format(monthNameFormatter))
                    .totalSpent(netSavings)
                    .transactionCount(txCount)
                    .averageTransactionAmount(avgAmount)
                    .build());
        }
        return savingsTrends;
    }
}
