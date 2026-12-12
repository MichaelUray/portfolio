package name.abuchen.portfolio.snapshot.security;

import java.math.BigInteger;
import java.text.MessageFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.ShortCandidates;
import name.abuchen.portfolio.snapshot.filter.ReadOnlyClient;
import name.abuchen.portfolio.snapshot.filter.ReadOnlyPortfolio;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.util.LazyValue;

/* package */ class SecurityPerformanceSnapshotBuilder<T extends BaseSecurityPerformanceRecord>
{
    private final Client client;
    private final CurrencyConverter converter;
    private final Interval interval;
    private final Set<Security> shortCandidates;
    private final WeightedPositionProjection projection;

    public SecurityPerformanceSnapshotBuilder(Client client, CurrencyConverter converter, Interval interval)
    {
        this(client, converter, interval, null);
    }

    SecurityPerformanceSnapshotBuilder(Client client, CurrencyConverter converter, Interval interval,
                    WeightedPositionProjection projection)
    {
        this.client = client;
        this.converter = converter;
        this.interval = interval;
        this.projection = projection;
        this.shortCandidates = classifyShortCandidates();
        if (projection != null)
            client.getSecurities().stream().filter(projection::hasWeightedShares).forEach(shortCandidates::add);
    }

    private Set<Security> classifyShortCandidates()
    {
        var portfolios = client.getPortfolios();
        var booked = portfolioTransactions(portfolios);
        var originalPortfolios = portfolios.stream().map(ReadOnlyPortfolio::unwrap).distinct().toList();
        var originals = portfolios.equals(originalPortfolios) ? booked : portfolioTransactions(originalPortfolios);

        var source = ReadOnlyClient.unwrap(client);
        var sourcePortfolios = source.getPortfolios();
        var originalFile = new LazyValue<>(() -> portfolioTransactions(sourcePortfolios));
        return booked.entrySet().stream().filter(entry -> {
            var security = entry.getKey();
            var transactions = entry.getValue();
            var selected = ShortCandidates.classify(security, transactions);
            var unweighted = originals.getOrDefault(security, List.of());
            if (selected.candidate())
                // Weight rounding alone must not trigger a short position.
                return originals == booked || ShortCandidates.classify(security, unweighted).candidate();
            if (sourcePortfolios.size() <= originalPortfolios.size() || selected.warning().isPresent())
                return false;

            if (!sameUnweightedBookings(transactions, unweighted))
                return false;
            var firstSale = firstIntradayShort(unweighted);
            if (firstSale == null)
                return false;

            // A prior short in the source file permits an intraday short in this view.
            var prior = originalFile.get().getOrDefault(security, List.of()).stream()
                            .filter(pair -> pair.getTransaction().getDateTime().toLocalDate().isBefore(firstSale.toLocalDate()))
                            .toList();
            return ShortCandidates.classify(security, prior).candidate();
        }).map(Map.Entry::getKey).collect(Collectors.toCollection(HashSet::new));
    }

    private static boolean sameUnweightedBookings(List<TransactionPair<?>> selected, List<TransactionPair<?>> originals)
    {
        if (selected.size() != originals.size())
            return false;
        for (int i = 0; i < selected.size(); i++)
        {
            var pair = selected.get(i);
            var originalPair = originals.get(i);
            var booking = (PortfolioTransaction) pair.getTransaction();
            var original = (PortfolioTransaction) originalPair.getTransaction();
            // Hiding the reference account can convert a sale to an outward delivery.
            if (ReadOnlyPortfolio.unwrap((Portfolio) pair.getOwner()) != originalPair.getOwner()
                            || !booking.getDateTime().equals(original.getDateTime())
                            || booking.getShares() != original.getShares()
                            || booking.getType().isPurchase() != original.getType().isPurchase())
                return false;
        }
        return true;
    }

    private record BookingDay(Portfolio portfolio, LocalDate date)
    {
        static BookingDay of(TransactionPair<?> pair)
        {
            return new BookingDay((Portfolio) pair.getOwner(), pair.getTransaction().getDateTime().toLocalDate());
        }
    }

    private LocalDateTime firstIntradayShort(List<TransactionPair<?>> transactions)
    {
        // Clock order is unambiguous only when all bookings for the depot and day have times.
        var untimedDays = transactions.stream().filter(pair -> {
            var date = pair.getTransaction().getDateTime();
            return date.getHour() == 0 && date.getMinute() == 0;
        }).map(BookingDay::of).collect(Collectors.toSet());
        var balances = new HashMap<Portfolio, BigInteger>();
        var ordered = transactions.stream().sorted(Comparator.comparing(pair -> pair.getTransaction().getDateTime()))
                        .toList();
        for (var pair : ordered)
        {
            var day = BookingDay.of(pair);
            var booking = (PortfolioTransaction) pair.getTransaction();
            var shares = BigInteger.valueOf(booking.getShares());
            var before = balances.getOrDefault(day.portfolio(), BigInteger.ZERO);
            var balance = booking.getType().isPurchase() ? before.add(shares) : before.subtract(shares);
            balances.put(day.portfolio(), balance);
            if (booking.getType() == PortfolioTransaction.Type.SELL && before.signum() >= 0 && balance.signum() < 0
                            && interval.contains(day.date()) && !untimedDays.contains(day))
                return booking.getDateTime();
        }
        return null;
    }

    private Map<Security, List<TransactionPair<?>>> portfolioTransactions(List<Portfolio> portfolios)
    {
        var transactions = new HashMap<Security, List<TransactionPair<?>>>();
        for (var portfolio : portfolios)
        {
            for (var transaction : portfolio.getTransactions())
            {
                if (transaction.getSecurity() != null && transaction.getDateTime() != null
                                && !transaction.getDateTime().toLocalDate().isAfter(interval.getEnd()))
                    transactions.computeIfAbsent(transaction.getSecurity(), security -> new ArrayList<>())
                                    .add(new TransactionPair<>(portfolio, transaction));
            }
        }
        return transactions;
    }

    public List<T> create(Class<T> type)
    {
        Map<Security, T> transactions = initRecords(type);

        for (Account account : client.getAccounts())
        {
            extractSecurityRelatedAccountTransactions(account, transactions);
        }

        for (Portfolio portfolio : client.getPortfolios())
        {
            extractSecurityRelatedPortfolioTransactions(type, portfolio, portfolio.getTransactions(), transactions);
            addPseudoValuationTransactions(portfolio, transactions);
        }

        transactions.values()
                        .forEach(item -> Collections.sort(item.getLineItems(), new CalculationLineItemComparator()));

        return transactions.values().stream().filter(item -> !item.getLineItems().isEmpty()).toList();
    }

    public List<T> create(Class<T> type, ClientSnapshot valuationAtStart, ClientSnapshot valuationAtEnd)
    {
        Map<Security, T> transactions = initRecords(type);

        for (Account account : client.getAccounts())
            extractSecurityRelatedAccountTransactions(account, transactions);

        for (Portfolio portfolio : client.getPortfolios())
            extractSecurityRelatedPortfolioTransactions(type, portfolio,
                            projection == null ? portfolio.getTransactions() : projection.transactions(portfolio),
                            transactions);

        addValuations(valuationAtStart, transactions, true);
        addValuations(valuationAtEnd, transactions, false);

        transactions.values()
                        .forEach(item -> Collections.sort(item.getLineItems(), new CalculationLineItemComparator()));

        return transactions.values().stream().filter(item -> !item.getLineItems().isEmpty()).toList();
    }

    private Map<Security, T> initRecords(Class<T> type)
    {
        Map<Security, T> records = new HashMap<>();

        try
        {
            var typeConstructor = type.getDeclaredConstructor(Client.class, Security.class, CurrencyConverter.class,
                            Interval.class, boolean.class);

            for (Security s : client.getSecurities())
            {
                records.put(s, typeConstructor.newInstance(client, s, converter, interval, shortCandidates.contains(s)));
            }
        }
        catch (ReflectiveOperationException e)
        {
            throw new IllegalArgumentException(e);
        }

        return records;
    }

    private void extractSecurityRelatedAccountTransactions(Account account, Map<Security, T> records)
    {
        for (AccountTransaction t : account.getTransactions()) // NOSONAR
        {
            if (t.getSecurity() == null)
                continue;

            if (!interval.contains(t.getDateTime()))
                continue;

            switch (t.getType())
            {
                case DIVIDENDS, INTEREST, TAXES, TAX_REFUND, FEES, FEES_REFUND:
                    records.get(t.getSecurity()).addLineItem(CalculationLineItem.of(account, t));
                    break;
                case BUY, SELL:
                    break;
                case DEPOSIT, REMOVAL, TRANSFER_IN, TRANSFER_OUT, INTEREST_CHARGE:
                default:
                    throw new IllegalArgumentException(t.toString());
            }
        }
    }

    private void extractSecurityRelatedPortfolioTransactions(Class<T> type, Portfolio portfolio,
                    List<PortfolioTransaction> bookings, Map<Security, T> records)
    {
        bookings.stream() //
                        .filter(t -> interval.contains(t.getDateTime())) //
                        .forEach(t -> records.computeIfAbsent(t.getSecurity(), s -> {

                            // must not happen because the records map is filled
                            // with _all_ securities of the client. However,
                            // #1836 reports a NPE exception here. Create a
                            // builder object to collect the transaction anyway.

                            PortfolioLog.warning(MessageFormat.format("Unidentified security ''{0}'' with UUID {1}", //$NON-NLS-1$
                                            s.getName(), s.getUUID()));

                            try
                            {
                                var typeConstructor = type.getDeclaredConstructor(Client.class, Security.class,
                                                CurrencyConverter.class, Interval.class, boolean.class);
                                return typeConstructor.newInstance(client, s, converter, interval, shortCandidates.contains(s));
                            }
                            catch (ReflectiveOperationException e)
                            {
                                throw new IllegalArgumentException(e);
                            }
                        }).addLineItem(CalculationLineItem.of(portfolio, t)));
    }

    private void addValuations(ClientSnapshot valuation, Map<Security, T> records, boolean opening)
    {
        var portfolios = valuation.getPortfolios();
        Map<Security, SecurityPrice> jointPrices = portfolios.size() > 1
                        && client.getSecurities().stream().anyMatch(valuation::usesWeightedValuation)
                                        ? valuation.getJointPortfolio().getValuationPrices() : Map.of();
        var sharesValued = new HashMap<Security, Long>();
        for (var snapshot : portfolios)
        {
            var date = snapshot.getTime().atStartOfDay();
            for (var position : snapshot.getPositions())
            {
                var security = position.getSecurity();
                var record = records.get(security);
                var jointPrice = jointPrices.get(security);
                if (jointPrice != null && valuation.usesWeightedValuation(security))
                {
                    long shares = position.getShares();
                    long total = sharesValued.merge(security, shares, Long::sum);
                    position = position.withJointValuation(jointPrice, total - shares);
                    if (record instanceof LazySecurityPerformanceRecord lazy)
                        lazy.useJointValuation(opening);
                }
                var item = opening ? CalculationLineItem.atStart(snapshot.getPortfolio(), position, date)
                                : CalculationLineItem.atEnd(snapshot.getPortfolio(), position, date);
                record.addLineItem(item);
            }
        }
    }

    private void addPseudoValuationTransactions(Portfolio portfolio, Map<Security, T> records)
    {
        PortfolioSnapshot snapshot = PortfolioSnapshot.create(portfolio, converter, interval.getStart());
        for (SecurityPosition position : snapshot.getPositions())
        {
            records.get(position.getSecurity()).addLineItem(
                            CalculationLineItem.atStart(portfolio, position, interval.getStart().atStartOfDay()));
        }

        snapshot = PortfolioSnapshot.create(portfolio, converter, interval.getEnd());
        for (SecurityPosition position : snapshot.getPositions())
        {
            records.get(position.getSecurity()).addLineItem(
                            CalculationLineItem.atEnd(portfolio, position, interval.getEnd().atStartOfDay()));
        }
    }
}
