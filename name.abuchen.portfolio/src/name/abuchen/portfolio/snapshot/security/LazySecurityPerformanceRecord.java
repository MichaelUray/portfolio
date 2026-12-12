package name.abuchen.portfolio.snapshot.security;

import java.lang.ref.WeakReference;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import name.abuchen.portfolio.math.Risk;
import name.abuchen.portfolio.math.Risk.Drawdown;
import name.abuchen.portfolio.math.Risk.Volatility;
import name.abuchen.portfolio.model.Adaptable;
import name.abuchen.portfolio.model.Annotated;
import name.abuchen.portfolio.model.Attributable;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.InvestmentVehicle;
import name.abuchen.portfolio.model.Named;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.PerformanceIndex;
import name.abuchen.portfolio.snapshot.security.CostCalculation.CostCalculationResult;
import name.abuchen.portfolio.snapshot.security.DividendCalculation.DividendCalculationResult;
import name.abuchen.portfolio.snapshot.trail.Trail;
import name.abuchen.portfolio.snapshot.trail.TrailProvider;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.util.LazyValue;

public final class LazySecurityPerformanceRecord extends BaseSecurityPerformanceRecord
                implements Adaptable, TrailProvider
{
    /**
     * The lazy weak value computes the value only when needed but also keeps
     * only a weak reference to it.
     */
    private static final class LazyWeakValue<V>
    {
        private WeakReference<V> reference = new WeakReference<>(null);
        private final Supplier<V> computeFunction;

        public LazyWeakValue(Supplier<V> computeFunction)
        {
            this.computeFunction = computeFunction;
        }

        public V get()
        {
            var answer = reference.get();
            if (answer != null)
                return answer;

            answer = computeFunction.get();
            reference = new WeakReference<>(answer);

            return answer;
        }
    }

    private final boolean shortCandidate;

    /**
     * internal rate of return of security {@link #calculateIRR()}
     */
    private final LazyValue<Double> irr = new LazyValue<>(
                    () -> Calculation.perform(IRRCalculation.class, converter, security, lineItems).getIRR());

    /**
     * weak reference to the performance index, because it can consume a lot of
     * memory in particular for large intervals
     */
    private final LazyWeakValue<PerformanceIndex> performanceIndex = new LazyWeakValue<>(
                    () -> PerformanceIndex.forInvestment(client, converter, security, interval, new ArrayList<>()));

    /**
     * True time-weighted rate of return
     */
    private final LazyValue<Double> twror = new LazyValue<>(() -> {
        var index = performanceIndex.get();
        return index.getFinalAccumulatedPercentage();
    });

    /**
     * Annualized True time-weighted rate of return
     */
    private final LazyValue<Double> twrorpa = new LazyValue<>(() -> {
        var index = performanceIndex.get();
        return index.getFinalAccumulatedAnnualizedPercentage();
    });

    /**
     * Max Drawdown and Max Drawdown Duration
     */
    private final LazyValue<Risk.Drawdown> drawdown = new LazyValue<>(() -> {
        var index = performanceIndex.get();
        return index.getDrawdown();
    });

    /**
     * Volatility and semi-volatility
     */
    private final LazyValue<Risk.Volatility> volatility = new LazyValue<>(() -> {
        var index = performanceIndex.get();
        return index.getVolatility();
    });

    private final LazyValue<DeltaCalculation> deltaCalculation = new LazyValue<>(this::calculateDelta);

    private boolean jointOpeningValuation;
    private boolean jointClosingValuation;

    void useJointValuation(boolean opening)
    {
        if (opening)
            jointOpeningValuation = true;
        else
            jointClosingValuation = true;
    }

    private DeltaCalculation calculateDelta()
    {
        var calculation = new DeltaCalculation(jointOpeningValuation, jointClosingValuation);
        Calculation.perform(calculation, converter, security, lineItems);
        if (jointOpeningValuation)
            calculation.addOpeningValuation(getOpeningValue());
        if (jointClosingValuation)
            calculation.addClosingValuation(getMarketValue());
        return calculation;
    }

    /**
     * delta = market value + sells + dividends - purchase costs
     */
    private final LazyValue<Money> delta = new LazyValue<>(() -> deltaCalculation.get().getDelta());

    /**
     * deltaPercent = delta / purchase costs + buy
     */
    private final LazyValue<Double> deltaPercent = new LazyValue<>(this::calculateDeltaPercent);

    /**
     * market value of holdings at end of period
     */
    // in order to minimize rounding error, first sum up individual values
    // and convert only then into the term currency
    private final LazyValue<Money> marketValue = new LazyValue<>(() -> this.lineItems.stream() //
                    .filter(data -> data instanceof CalculationLineItem.ValuationAtEnd)
                    .map(CalculationLineItem::getValue) //
                    .collect(MoneyCollectors.sum(security.getCurrencyCode())) //
                    .with(converter.at(interval.getEnd())));

    /**
     * market value of holdings at the beginning of the period
     */
    // as with the market value at the end, first sum up the individual values
    // and convert only then into the term currency
    private final LazyValue<Money> openingValue = new LazyValue<>(() -> this.lineItems.stream() //
                    .filter(data -> data instanceof CalculationLineItem.ValuationAtStart)
                    .map(CalculationLineItem::getValue) //
                    .collect(MoneyCollectors.sum(security.getCurrencyCode())) //
                    .with(converter.at(interval.getStart())));

    /**
     * Latest quote
     */
    private final LazyValue<SecurityPrice> quote = new LazyValue<>(() -> security.getSecurityPrice(interval.getEnd()));

    /**
     * Quote in term currency, i.e., the reporting currency used to calculate
     * the record.
     */
    private final LazyValue<Quote> quoteInTermCurrency = new LazyValue<>(() -> {
        var price = quote.get();
        return converter.convert(price.getDate(), Quote.of(security.getCurrencyCode(), price.getValue()));
    });

    private final LazyValue<CostCalculationResult> costCalculation = new LazyValue<>(
                    this::calculateCost);

    private final LazyValue<Long> sharesHeld = new LazyValue<>(
                    () -> Calculation.perform(SharesHeldCalculation.class, converter, security, lineItems)
                                    .getSharesHeld());

    /**
     * cost of shares held
     */
    private Money getCostMoney(CostMethod costMethod, TaxesAndFees taxesAndFees)
    {
        return switch (costMethod)
        {
            case FIFO -> taxesAndFees.isIncluded() ? costCalculation.get().fifoCost()
                            : costCalculation.get().netFifoCost();

            case MOVING_AVERAGE -> taxesAndFees.isIncluded() ? costCalculation.get().movingAverageCost()
                            : costCalculation.get().netMovingAverageCost();
        };
    }

    private final LazyValue<DividendCalculationResult> dividendCalculation = new LazyValue<>(() -> {
        // ensure cost calculation is done (and has calculated
        // moving averages)
        costCalculation.get();
        return Calculation.perform(DividendCalculation.class, converter, security, lineItems).getResult();
    });

    private final LazyValue<CapitalGainsCalculation> capitalGains = new LazyValue<>(
                    () -> calculateFifoGains(TaxesAndFees.NOT_INCLUDED));

    private final LazyValue<CapitalGainsCalculationMovingAverage> capitalGainsMovingAvg = new LazyValue<>(
                    () -> calculateMovingAverageGains(TaxesAndFees.NOT_INCLUDED));

    /**
     * The same two engines, but measuring against the cost basis that includes
     * the taxes and fees embedded in a trade. Kept as separate lazy values
     * because - unlike the cost variants, which one pass yields together - each
     * basis drives its own pass.
     */
    private final LazyValue<CapitalGainsCalculation> capitalGainsWithCharges = new LazyValue<>(
                    () -> calculateFifoGains(TaxesAndFees.INCLUDED));

    private final LazyValue<CapitalGainsCalculationMovingAverage> capitalGainsMovingAvgWithCharges = new LazyValue<>(
                    () -> calculateMovingAverageGains(TaxesAndFees.INCLUDED));

    /* package */ LazySecurityPerformanceRecord(Client client, Security security, CurrencyConverter converter,
                    Interval interval, boolean shortCandidate)
    {
        super(client, security, converter, interval);
        this.shortCandidate = shortCandidate;
    }

    private CostCalculationResult calculateCost()
    {
        return Calculation.perform(new CostCalculation(shortCandidate), converter, security, lineItems).getResult();
    }

    private CapitalGainsCalculation calculateFifoGains(TaxesAndFees taxesAndFees)
    {
        return Calculation.perform(new CapitalGainsCalculation(taxesAndFees, shortCandidate), converter, security,
                        lineItems);
    }

    private CapitalGainsCalculationMovingAverage calculateMovingAverageGains(TaxesAndFees taxesAndFees)
    {
        return Calculation.perform(new CapitalGainsCalculationMovingAverage(taxesAndFees, shortCandidate), converter,
                        security, lineItems);
    }

    private Double calculateDeltaPercent()
    {
        return shortCandidate ? null : deltaCalculation.get().getDeltaPercent();
    }

    public Double getIrr()
    {
        return irr.get();
    }

    public Double getTrueTimeWeightedRateOfReturn()
    {
        return twror.get();
    }

    public Double getTrueTimeWeightedRateOfReturnAnnualized()
    {
        return twrorpa.get();
    }

    public Drawdown getDrawdown()
    {
        return drawdown.get();
    }

    public Volatility getVolatility()
    {
        return volatility.get();
    }

    public Money getDelta()
    {
        return delta.get();
    }

    public Double getDeltaPercent()
    {
        return deltaPercent.get();
    }

    public Money getMarketValue()
    {
        return marketValue.get();
    }

    /**
     * The value of the position held at the start of the interval, the
     * counterpart to {@link #getMarketValue()}. Zero for a position that was
     * first acquired during the interval.
     */
    public Money getOpeningValue()
    {
        return openingValue.get();
    }

    public Quote getQuote()
    {
        return Quote.of(security.getCurrencyCode(), quote.get().getValue());
    }

    public Quote getQuoteInTermCurrency()
    {
        return quoteInTermCurrency.get();
    }

    public SecurityPrice getLatestSecurityPrice()
    {
        return quote.get();
    }

    /**
     * cost of shares held
     */
    public Money getCost(CostMethod costMethod, TaxesAndFees taxesAndFees)
    {
        return getCostMoney(costMethod, taxesAndFees);
    }

    private record OpenFifoValuation(CostCalculationResult costs, CapitalGainsRecord gains)
    {
    }

    private final LazyValue<Optional<OpenFifoValuation>> openFifoValuation = new LazyValue<>(() -> {
        var relevantItems = lineItemsForOpenPositions();
        var costs = Calculation.perform(new CostCalculation(true), converter, security, relevantItems).getResult();
        if (costs.hasMissingTransferBasis())
            return Optional.empty();

        var gains = Calculation.perform(new CapitalGainsCalculation(TaxesAndFees.NOT_INCLUDED, true), converter, security,
                        relevantItems).getUnrealizedCapitalGains();
        return Optional.of(new OpenFifoValuation(costs, gains));
    });

    /**
     * FIFO purchase value of the open positions, if their basis is known.
     */
    public Optional<Money> getOpenFifoCost(TaxesAndFees taxesAndFees)
    {
        return getOpenFifoCosts().map(costs -> taxesAndFees.isIncluded() ? costs.fifoCost() : costs.netFifoCost());
    }

    private Optional<CostCalculationResult> getOpenFifoCosts()
    {
        var costs = costCalculation.get();
        return shortCandidate && costs.hasMissingTransferBasis() ? openFifoValuation.get().map(OpenFifoValuation::costs)
                        : Optional.of(costs);
    }

    public Optional<CapitalGainsRecord> getOpenFifoCapitalGains()
    {
        return shortCandidate && costCalculation.get().hasMissingTransferBasis() ? openFifoValuation.get().map(OpenFifoValuation::gains)
                        : Optional.of(getUnrealizedCapitalGains(CostMethod.FIFO));
    }

    private List<CalculationLineItem> lineItemsForOpenPositions()
    {
        var depots = new HashSet<TransactionOwner<?>>();
        var transfers = new HashMap<TransactionOwner<?>, List<TransactionOwner<?>>>();
        for (var item : lineItems)
        {
            if (item instanceof CalculationLineItem.ValuationAtEnd)
                depots.add(item.getOwner());
            else if (item.getTransaction().orElse(null) instanceof PortfolioTransaction t
                            && t.getType() == PortfolioTransaction.Type.TRANSFER_IN)
            {
                var source = t.getCrossEntry().getCrossOwner(t);
                var target = item.getOwner();
                transfers.computeIfAbsent(source, owner -> new ArrayList<>()).add(target);
                transfers.computeIfAbsent(target, owner -> new ArrayList<>()).add(source);
            }
        }

        var groups = new HashMap<TransactionOwner<?>, TransactionOwner<?>>();
        for (var depot : depots)
        {
            if (groups.putIfAbsent(depot, depot) != null)
                continue;

            var queue = new ArrayDeque<TransactionOwner<?>>();
            queue.add(depot);
            while (!queue.isEmpty())
            {
                for (var linked : transfers.getOrDefault(queue.remove(), List.of()))
                {
                    if (groups.putIfAbsent(linked, depot) == null)
                        queue.add(linked);
                }
            }
        }

        // An open lot in one group cannot keep a closed chain open in another.
        var byGroup = new HashMap<TransactionOwner<?>, List<CalculationLineItem>>();
        for (var item : lineItems)
        {
            var group = groups.get(item.getOwner());
            if (group != null)
                byGroup.computeIfAbsent(group, owner -> new ArrayList<>()).add(item);
        }

        var relevant = new HashSet<CalculationLineItem>();
        byGroup.values().forEach(items -> relevant.addAll(afterLastFlatDay(items)));
        return lineItems.stream().filter(relevant::contains).toList();
    }

    private static List<CalculationLineItem> afterLastFlatDay(List<CalculationLineItem> items)
    {
        var balances = new HashMap<TransactionOwner<?>, BigInteger>();
        LocalDate day = null;
        int start = 0;
        for (int i = 0; i < items.size(); i++)
        {
            var item = items.get(i);
            var itemDay = item.getDateTime().toLocalDate();
            if (!itemDay.equals(day) && balances.isEmpty())
                start = i;
            day = itemDay;

            BigInteger shares;
            if (item instanceof CalculationLineItem.ValuationAtStart)
            {
                shares = BigInteger.valueOf(item.getSecurityPosition().orElseThrow().getShares());
            }
            else if (item.getTransaction().orElse(null) instanceof PortfolioTransaction t)
            {
                shares = BigInteger.valueOf(t.getShares());
                if (!t.getType().isPurchase())
                    shares = shares.negate();
            }
            else
            {
                continue;
            }

            if (shares.signum() != 0)
                balances.merge(item.getOwner(), shares, (held, change) -> {
                    var total = held.add(change);
                    return total.signum() == 0 ? null : total;
                });
        }
        // A transfer can temporarily unbalance the book within a day.
        return items.subList(start, items.size());
    }

    public Optional<Money> getOpenFifoGainsOnHoldings()
    {
        return getOpenFifoCost(TaxesAndFees.INCLUDED).map(cost -> getMarketValue().subtract(cost));
    }

    public Optional<Double> getOpenFifoGainsOnHoldingsPercent()
    {
        return getOpenFifoCost(TaxesAndFees.INCLUDED).map(cost -> capitalGainsOnHoldingsPercent(getMarketValue(), cost));
    }

    public Money getCapitalGainsOnHoldings(CostMethod costMethod)
    {
        return marketValue.get().subtract(getCostMoney(costMethod, TaxesAndFees.INCLUDED));
    }

    public Double getCapitalGainsOnHoldingsPercent(CostMethod costMethod)
    {
        return capitalGainsOnHoldingsPercent(marketValue.get(), getCostMoney(costMethod, TaxesAndFees.INCLUDED));
    }

    private double capitalGainsOnHoldingsPercent(Money mv, Money cost)
    {
        if (mv.getAmount() == 0L && cost.getAmount() == 0L)
            return 0d;
        else if (shortCandidate && cost.getAmount() < 0L)
            return (mv.getAmount() - (double) cost.getAmount()) / -((double) cost.getAmount());
        else
            return ((double) mv.getAmount() / (double) cost.getAmount()) - 1;
    }

    public Money getFees()
    {
        return costCalculation.get().fees();
    }

    public Money getTaxes()
    {
        return costCalculation.get().taxes();
    }

    public Long getSharesHeld()
    {
        return sharesHeld.get();
    }

    public Quote getCostPerSharesHeld(CostMethod costMethod, TaxesAndFees taxesAndFees)
    {
        var sharesHeldForCostCalculation = costCalculation.get().sharesHeld();
        Money cost = getCostMoney(costMethod, taxesAndFees);

        if (shortCandidate && sharesHeldForCostCalculation == 0)
            return Quote.of(cost.getCurrencyCode(), 0);

        return Quote.of(cost.getCurrencyCode(), Math.round(cost.getAmount() / (double) sharesHeldForCostCalculation
                        * Values.Share.factor() * Values.Quote.factorToMoney()));
    }

    public Money getSumOfDividends()
    {
        return dividendCalculation.get().sum();
    }

    public Integer getDividendEventCount()
    {
        return dividendCalculation.get().numOfEvents();
    }

    public LocalDate getLastDividendPayment()
    {
        return dividendCalculation.get().lastDividendPayment();
    }

    public Periodicity getPeriodicity()
    {
        return dividendCalculation.get().periodicity();
    }

    /**
     * Gets the rate of return of dividends per year as a percentage of
     * invested.
     *
     * @return rate of return per year on success, else 0
     */
    public Double getRateOfReturnPerYear()
    {
        return dividendCalculation.get().rateOfReturnPerYear();
    }

    public Double getTotalRateOfReturnDiv(CostMethod costMethod)
    {
        var costs = costCalculation.get();
        var cost = getCostMoney(costMethod, TaxesAndFees.INCLUDED);

        return costs.sharesHeld() > 0 ? (double) dividendCalculation.get().sum().getAmount() / (double) cost.getAmount()
                        : 0;
    }

    public CapitalGainsRecord getRealizedCapitalGains(CostMethod costMethod)
    {
        return getRealizedCapitalGains(costMethod, TaxesAndFees.NOT_INCLUDED);
    }

    /**
     * The gains realized during the interval, measured against a cost basis
     * that includes or excludes the taxes and fees embedded in a trade.
     * <p>
     * {@link TaxesAndFees#NOT_INCLUDED} is what
     * {@link name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot} needs:
     * its breakdown carries fees and taxes as separate terms and would
     * otherwise subtract them twice. {@link TaxesAndFees#INCLUDED} is the basis
     * that lines up with {@link #getCost(CostMethod, TaxesAndFees)}.
     */
    public CapitalGainsRecord getRealizedCapitalGains(CostMethod costMethod, TaxesAndFees taxesAndFees)
    {
        return switch (costMethod)
        {
            case FIFO -> taxesAndFees.isIncluded() ? capitalGainsWithCharges.get().getRealizedCapitalGains()
                            : capitalGains.get().getRealizedCapitalGains();

            case MOVING_AVERAGE -> taxesAndFees.isIncluded()
                            ? capitalGainsMovingAvgWithCharges.get().getRealizedCapitalGains()
                            : capitalGainsMovingAvg.get().getRealizedCapitalGains();
        };
    }

    public CapitalGainsRecord getUnrealizedCapitalGains(CostMethod costMethod)
    {
        return getUnrealizedCapitalGains(costMethod, TaxesAndFees.NOT_INCLUDED);
    }

    /**
     * The gains on the positions still held at the end of the interval. See
     * {@link #getRealizedCapitalGains(CostMethod, TaxesAndFees)} for the
     * meaning of the cost basis.
     */
    public CapitalGainsRecord getUnrealizedCapitalGains(CostMethod costMethod, TaxesAndFees taxesAndFees)
    {
        return switch (costMethod)
        {
            case FIFO -> taxesAndFees.isIncluded() ? capitalGainsWithCharges.get().getUnrealizedCapitalGains()
                            : capitalGains.get().getUnrealizedCapitalGains();

            case MOVING_AVERAGE -> taxesAndFees.isIncluded()
                            ? capitalGainsMovingAvgWithCharges.get().getUnrealizedCapitalGains()
                            : capitalGainsMovingAvg.get().getUnrealizedCapitalGains();
        };
    }

    @Override
    public <T> T adapt(Class<T> type)
    {
        if (type == Security.class)
            return type.cast(security);
        else if (type == Attributable.class)
            return type.cast(security);
        else if (type == Named.class)
            return type.cast(security);
        else if (type == InvestmentVehicle.class)
            return type.cast(security);
        else if (type == Annotated.class)
            return type.cast(security);
        else
            return null;
    }

    @Override
    public Optional<Trail> explain(String key)
    {
        switch (key)
        {
            case Trails.FIFO_COST:
                return getOpenFifoCosts().flatMap(costs -> Trail.of(getSecurityName(), costs.fifoCostTrail()));
            case Trails.REALIZED_CAPITAL_GAINS:
                return Trail.of(getSecurityName(), getRealizedCapitalGains(CostMethod.FIFO).getCapitalGainsTrail());
            case Trails.REALIZED_CAPITAL_GAINS_FOREX:
                return Trail.of(getSecurityName(),
                                getRealizedCapitalGains(CostMethod.FIFO).getForexCapitalGainsTrail());
            case Trails.UNREALIZED_CAPITAL_GAINS:
                return getOpenFifoCapitalGains()
                                .flatMap(gains -> Trail.of(getSecurityName(), gains.getCapitalGainsTrail()));
            case Trails.UNREALIZED_CAPITAL_GAINS_FOREX:
                return getOpenFifoCapitalGains()
                                .flatMap(gains -> Trail.of(getSecurityName(), gains.getForexCapitalGainsTrail()));
            default:
                return Optional.empty();
        }
    }

}
