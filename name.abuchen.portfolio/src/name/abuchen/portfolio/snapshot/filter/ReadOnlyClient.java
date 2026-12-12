package name.abuchen.portfolio.snapshot.filter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.snapshot.ShortCandidates;
import name.abuchen.portfolio.util.LazyValue;

public class ReadOnlyClient extends Client
{
    record WeightedShares(PortfolioTransaction original, BigDecimal quantity, BigDecimal weight)
    {
    }

    private final Client source;
    private final Map<PortfolioTransaction, WeightedShares> weightedShares = new IdentityHashMap<>();
    private final Map<PortfolioTransaction, PortfolioTransaction> splitPriceSources = new IdentityHashMap<>();
    private final Set<Security> weightedSecurities = Collections.newSetFromMap(new IdentityHashMap<>());
    private final LazyValue<Map<Security, ShortCandidates.History>> originalHistories = new LazyValue<>(
                    this::classifyOriginalHistories);

    ReadOnlyClient(Client source)
    {
        super();

        this.source = Objects.requireNonNull(source);

        super.setBaseCurrency(source.getBaseCurrency());
    }

    @Override
    public void addSecurity(Security security)
    {
        throw new UnsupportedOperationException();
    }

    void internalAddSecurity(Security security)
    {
        super.addSecurity(security);
    }

    @Override
    public void removeSecurity(Security security)
    {
        throw new UnsupportedOperationException();
    }

    @Override
    public void addAccount(Account account)
    {
        throw new UnsupportedOperationException();
    }

    void internalAddAccount(Account account)
    {
        super.addAccount(account);
    }

    @Override
    public void removeAccount(Account account)
    {
        throw new UnsupportedOperationException();
    }

    @Override
    public void addPortfolio(Portfolio portfolio)
    {
        throw new UnsupportedOperationException();
    }

    void internalAddPortfolio(Portfolio portfolio)
    {
        super.addPortfolio(portfolio);
    }

    @Override
    public void removePortfolio(Portfolio portfolio)
    {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setProperty(String key, String value)
    {
        throw new UnsupportedOperationException();
    }

    @Override
    public void setBaseCurrency(String baseCurrency)
    {
        throw new UnsupportedOperationException();
    }

    void internalWeightShares(PortfolioTransaction original, PortfolioTransaction copy, BigDecimal weight)
    {
        internalWeightShares(original, copy, weight, false);
    }

    void internalRecordTransferOrigin(PortfolioTransaction original, PortfolioTransaction copy, BigDecimal weight)
    {
        internalWeightShares(original, copy, weight, true);
    }

    private void internalWeightShares(PortfolioTransaction original, PortfolioTransaction copy, BigDecimal weight,
                    boolean keepUnweightedOrigin)
    {
        if (original.getSecurity() == null)
            return;

        var inherited = source instanceof ReadOnlyClient view ? view.weightedShares.get(original) : null;
        if (!keepUnweightedOrigin && inherited == null && weight.compareTo(Classification.ONE_HUNDRED_PERCENT_BD) == 0)
            return;

        var fraction = weight.divide(Classification.ONE_HUNDRED_PERCENT_BD);
        var quantity = inherited == null ? BigDecimal.valueOf(original.getShares()) : inherited.quantity();
        var originalWeight = inherited == null ? weight : inherited.weight().multiply(fraction);
        if (originalWeight.compareTo(Classification.ONE_HUNDRED_PERCENT_BD) != 0)
            weightedSecurities.add(original.getSecurity());
        weightedShares.put(copy, new WeightedShares(inherited == null ? original : inherited.original(),
                        quantity.multiply(fraction), originalWeight));
    }

    private Map<Security, ShortCandidates.History> classifyOriginalHistories()
    {
        var transactions = new LinkedHashMap<Security, List<TransactionPair<?>>>();
        getPortfolios().stream().map(ReadOnlyPortfolio::unwrap).distinct().forEach(portfolio -> {
            for (var transaction : portfolio.getTransactions())
            {
                var security = transaction.getSecurity();
                if (security != null)
                    transactions.computeIfAbsent(security, ignored -> new ArrayList<>())
                                    .add(new TransactionPair<>(portfolio, transaction));
            }
        });
        return transactions.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                        entry -> ShortCandidates.history(entry.getKey(), entry.getValue())));
    }

    public boolean isWeightedShortAt(Security security, LocalDate date)
    {
        if (!weightedSecurities.contains(security))
            return false;
        var history = originalHistories.get().get(security);
        return history != null && history.isCandidateAt(date);
    }

    boolean hasWeightedShares(Security security)
    {
        if (!weightedSecurities.contains(security))
            return false;
        var history = originalHistories.get().get(security);
        return history != null && history.hasCandidate();
    }

    boolean hasWeightedShares()
    {
        return weightedSecurities.stream().anyMatch(this::hasWeightedShares);
    }

    WeightedShares weightedShares(PortfolioTransaction booking)
    {
        return weightedShares.get(booking);
    }

    void internalRecordSplitPriceSource(PortfolioTransaction original, PortfolioTransaction... parts)
    {
        var priceSource = getSplitPriceSource(source, original);
        for (var part : parts)
            splitPriceSources.put(part, priceSource);
    }

    void internalCopySplitPriceSource(PortfolioTransaction original, PortfolioTransaction copy)
    {
        var priceSource = getSplitPriceSource(source, original);
        if (priceSource != original)
            splitPriceSources.put(copy, priceSource);
    }

    static PortfolioTransaction getSplitPriceSource(Client client, PortfolioTransaction booking)
    {
        return client instanceof ReadOnlyClient view ? view.splitPriceSources.getOrDefault(booking, booking) : booking;
    }

    public static Client unwrap(Client client)
    {
        return client instanceof ReadOnlyClient readOnly ? unwrap(readOnly.source) : client;
    }
}
