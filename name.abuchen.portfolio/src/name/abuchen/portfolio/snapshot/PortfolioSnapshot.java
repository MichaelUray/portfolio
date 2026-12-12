package name.abuchen.portfolio.snapshot;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.Taxonomy;
import name.abuchen.portfolio.model.Transaction;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.snapshot.filter.ReadOnlyPortfolio;

public class PortfolioSnapshot
{
    // Projected bookings have a new identity on each calculation.
    static final Comparator<PortfolioTransaction> BY_WEIGHTED_FALLBACK = Comparator
                    .comparing(PortfolioTransaction::getDateTime).thenComparingLong(PortfolioTransaction::getAmount);

    // //////////////////////////////////////////////////////////////
    // factory methods
    // //////////////////////////////////////////////////////////////

    public static PortfolioSnapshot create(Portfolio portfolio, CurrencyConverter converter, LocalDate date)
    {
        return create(portfolio, converter, date, portfolio.getTransactions(), UnaryOperator.identity(),
                        security -> false);
    }

    public static PortfolioSnapshot create(Portfolio portfolio, CurrencyConverter converter, LocalDate date,
                    List<PortfolioTransaction> transactions, UnaryOperator<PortfolioTransaction> priceSource)
    {
        return create(portfolio, converter, date, transactions, priceSource, security -> false);
    }

    public static PortfolioSnapshot create(Portfolio portfolio, CurrencyConverter converter, LocalDate date,
                    List<PortfolioTransaction> transactions, UnaryOperator<PortfolioTransaction> priceSource,
                    Predicate<Security> weighted)
    {
        var flatPositionPrices = new HashMap<Security, SecurityPrice>();
        List<SecurityPosition> positions = transactions //
                        .stream() //
                        .filter(t -> !t.getDateTime().toLocalDate().isAfter(date)) //
                        .collect(Collectors.groupingBy(PortfolioTransaction::getSecurity)) //
                        .entrySet() //
                        .stream() //
                        .map(e -> {
                            SecurityPrice price = e.getKey().getSecurityPrice(date);

                            if (price.getValue() == 0L)
                            {
                                // try to fallback to the price of the last
                                // transaction
                                List<PortfolioTransaction> tx = e.getValue();

                                Comparator<? super PortfolioTransaction> byDate = weighted.test(e.getKey())
                                                ? BY_WEIGHTED_FALLBACK : Transaction.BY_DATE;
                                Optional<PortfolioTransaction> last = tx.stream().max(byDate);

                                if (last.isPresent())
                                {
                                    PortfolioTransaction t = priceSource.apply(last.get());
                                    price = new SecurityPrice(t.getDateTime().toLocalDate(),
                                                    t.getGrossPricePerShare(
                                                                    converter.with(e.getKey().getCurrencyCode()))
                                                                    .getAmount());
                                }
                            }
                            var position = new SecurityPosition(e.getKey(), converter, price, e.getValue());
                            if (position.getShares() == 0 && weighted.test(e.getKey()))
                                flatPositionPrices.put(e.getKey(), price);
                            return position;
                        }) //
                        .filter(p -> p.getShares() != 0) //
                        .collect(Collectors.toList());

        return new PortfolioSnapshot(portfolio, converter, date, positions, transactions, flatPositionPrices);
    }

    public static PortfolioSnapshot merge(List<PortfolioSnapshot> snapshots, CurrencyConverter converter)
    {
        return merge(snapshots, converter, UnaryOperator.identity(), security -> false);
    }

    public static PortfolioSnapshot merge(List<PortfolioSnapshot> snapshots, CurrencyConverter converter,
                    UnaryOperator<PortfolioTransaction> priceSource, Predicate<Security> weighted)
    {
        if (snapshots.isEmpty())
            throw new IllegalArgumentException("Error: PortfolioSnapshots to be merged must not be empty"); //$NON-NLS-1$

        Portfolio portfolio = new Portfolio()
        {
            @Override
            public void shallowDeleteTransaction(PortfolioTransaction transaction, Client client)
            {
                throw new UnsupportedOperationException();
            }

            @Override
            public void deleteTransaction(PortfolioTransaction transaction, Client client)
            {
                throw new UnsupportedOperationException();
            }
        };
        portfolio.setName(Messages.LabelJointPortfolio);
        Account referenceAccount = new Account(Messages.LabelJointPortfolio);
        referenceAccount.setCurrencyCode(converter.getTermCurrency());
        portfolio.setReferenceAccount(referenceAccount);

        snapshots.forEach(s -> portfolio.addAllTransaction(s.transactions));

        return create(portfolio, snapshots.getFirst().getCurrencyConverter(), snapshots.getFirst().getTime(),
                        portfolio.getTransactions(), priceSource, weighted);
    }

    // //////////////////////////////////////////////////////////////
    // instance impl
    // //////////////////////////////////////////////////////////////

    private final Portfolio portfolio;
    private final CurrencyConverter converter;
    private final LocalDate date;
    private final List<SecurityPosition> positions;
    private final List<PortfolioTransaction> transactions;
    private final Map<Security, SecurityPrice> flatPositionPrices;

    private PortfolioSnapshot(Portfolio source, CurrencyConverter converter, LocalDate date,
                    List<SecurityPosition> positions, List<PortfolioTransaction> transactions,
                    Map<Security, SecurityPrice> flatPositionPrices)
    {
        this.portfolio = source;
        this.converter = converter;
        this.date = date;
        this.positions = positions;
        this.transactions = transactions;
        this.flatPositionPrices = flatPositionPrices;
    }

    public Portfolio getPortfolio()
    {
        return portfolio;
    }

    /**
     * Returns the underlying portfolio which was the basis for the data even if
     * the portfolio was filtered.
     */
    public Portfolio unwrapPortfolio()
    {
        return portfolio instanceof ReadOnlyPortfolio readOnly ? readOnly.unwrap() : portfolio;
    }

    public CurrencyConverter getCurrencyConverter()
    {
        return converter;
    }

    public LocalDate getTime()
    {
        return date;
    }

    public List<SecurityPosition> getPositions()
    {
        return positions;
    }

    public Map<Security, SecurityPosition> getPositionsBySecurity()
    {
        return positions.stream().collect(Collectors.toMap(SecurityPosition::getSecurity, p -> p));
    }

    public Map<Security, SecurityPrice> getValuationPrices()
    {
        var prices = new HashMap<>(flatPositionPrices);
        for (var position : positions)
            prices.put(position.getSecurity(), position.getPrice());
        return prices;
    }

    public Money getValue()
    {
        return positions.stream() //
                        .map(SecurityPosition::calculateValue) //
                        .map(money -> money.with(converter.at(date))) //
                        .collect(MoneyCollectors.sum(converter.getTermCurrency()));
    }

    public GroupByTaxonomy groupByTaxonomy(Taxonomy taxonomy)
    {
        return new GroupByTaxonomy(taxonomy, this);
    }
}
