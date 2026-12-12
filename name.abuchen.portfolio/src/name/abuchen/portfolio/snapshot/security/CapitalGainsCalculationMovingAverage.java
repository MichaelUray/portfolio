package name.abuchen.portfolio.snapshot.security;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.time.LocalDateTime;
import java.util.List;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.math.Apportionment;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;

/* package */class CapitalGainsCalculationMovingAverage extends AbstractCapitalGainsCalculation
{
    private long heldShares = 0;
    private long movingAverageCost = 0;
    private long movingAverageCostForex = 0;

    private final TaxesAndFees taxesAndFees;
    private final boolean shortCandidate;

    /**
     * Measures gains against the cost basis with or without the taxes and fees
     * embedded in a trade. {@link TaxesAndFees#NOT_INCLUDED} is the basis
     * {@link name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot} needs,
     * because it carries fees and taxes as separate terms of its breakdown and
     * would otherwise subtract them twice.
     */
    public CapitalGainsCalculationMovingAverage(TaxesAndFees taxesAndFees, boolean shortCandidate)
    {
        this.taxesAndFees = taxesAndFees;
        this.shortCandidate = shortCandidate;
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.ValuationAtStart valuation)
    {
        SecurityPosition position = valuation.getSecurityPosition().orElseThrow(IllegalArgumentException::new);

        Money value = valuation.getValue();
        Money converted = value.with(converter.at(valuation.getDateTime()));

        movingAverageCost += converted.getAmount();
        movingAverageCostForex += value.getAmount();
        heldShares += position.getShares();
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.TransactionItem transactionItem,
                    PortfolioTransaction t)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = getSecurity().getCurrencyCode();

        // the basis: the gross value leaves out the taxes and fees embedded in
        // the trade, the monetary amount takes them in - on both legs, as a
        // sale's gross value is the proceeds before the charges are deducted
        var forexBasis = taxesAndFees.isIncluded()
                        ? t.getMonetaryAmount(converter.with(securityCurrency)).getAmount()
                        : t.getGrossValue(converter.with(securityCurrency)).getAmount();
        var termBasis = taxesAndFees.isIncluded() ? t.getMonetaryAmount(converter).getAmount()
                        : t.getGrossValue(converter).getAmount();

        if (shortCandidate && WeightedPositionProjection.isRoundedToZero(t))
        {
            long flow = t.getType().isPurchase() ? -termBasis : termBasis;
            realizedCapitalGains.addCapitalGains(Money.of(termCurrency, flow));
            return;
        }

        switch (t.getType())
        {
            case BUY, DELIVERY_INBOUND:
                apply(1, t.getShares(), termBasis, forexBasis);
                break;

            case SELL, DELIVERY_OUTBOUND:
                if (shortCandidate)
                    apply(-1, t.getShares(), termBasis, forexBasis);
                else
                    sell(t, termBasis, forexBasis);
                break;

            case TRANSFER_IN, TRANSFER_OUT:
                // ignore --> not relevant for moving average
                break;
            default:
                throw new UnsupportedOperationException();
        }
    }

    /** Opposite positions close at moving average; excess shares open a new position. */
    private void apply(int direction, long shares, long termBasis, long forexBasis)
    {
        if (direction < 0 && shares == 0 && heldShares == 0)
        {
            // With no shares, the proceeds remain fully realized.
            realizedCapitalGains.addCapitalGains(Money.of(getTermCurrency(), termBasis));
            return;
        }

        if (!shortCandidate || heldShares == 0 || Long.signum(heldShares) == direction)
        {
            movingAverageCost += direction * termBasis;
            movingAverageCostForex += direction * forexBasis;
            heldShares += direction * shares;
            return;
        }

        long held = Math.abs(heldShares);
        long closed = Math.min(shares, held);
        long rest = shares - closed;

        long closingBasis = rest == 0 ? termBasis : Apportionment.portion(termBasis, closed, shares);
        long closingBasisForex = rest == 0 ? forexBasis : Apportionment.portion(forexBasis, closed, shares);

        // Crossing zero releases the entire previous cost basis.
        var averageCosts = rest > 0 ? movingAverageCost : Math.round(movingAverageCost / (double) held * closed);
        var averageCostsForex = rest > 0 ? movingAverageCostForex
                        : Math.round(movingAverageCostForex / (double) held * closed);

        realize(-direction * closingBasis, averageCosts, averageCostsForex, termBasis, forexBasis);
        heldShares += direction * closed;

        if (rest > 0)
        {
            movingAverageCost = direction * (termBasis - closingBasis);
            movingAverageCostForex = direction * (forexBasis - closingBasisForex);
            heldShares = direction * rest;
        }
    }

    private void sell(PortfolioTransaction t, long termBasis, long forexBasis)
    {
        long sold = t.getShares();
        long remaining = heldShares - sold;
        if (remaining < 0)
        {
            movingAverageCost = 0;
            movingAverageCostForex = 0;
            heldShares = 0;
            PortfolioLog.warning(MessageFormat.format(Messages.MsgNegativeHoldingsDuringFIFOCostCalculation,
                            Values.Share.format(sold), t.getSecurity().getName(),
                            Values.DateTime.format(t.getDateTime())));
            return;
        }

        var averageCosts = Math.round(movingAverageCost / (double) heldShares * sold);
        var averageCostsForex = Math.round(movingAverageCostForex / (double) heldShares * sold);
        realize(termBasis, averageCosts, averageCostsForex, termBasis, forexBasis);
        heldShares = remaining;
    }

    private void realize(long proceeds, long averageCosts, long averageCostsForex, long termBasis, long forexBasis)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = getSecurity().getCurrencyCode();
        long gain = proceeds - averageCosts;
        long gainForex = 0L;

        // A worthless delivery has no exchange rate.
        if (!termCurrency.equals(securityCurrency) && forexBasis != 0)
        {
            // The amount ratio gives the booked rate in the reporting currency.
            var exchangeRate = BigDecimal.valueOf(termBasis / (double) forexBasis).setScale(Values.MC.getPrecision(),
                            Values.MC.getRoundingMode());

            gainForex = BigDecimal.valueOf(averageCostsForex) //
                            .multiply(exchangeRate) //
                            .subtract(BigDecimal.valueOf(averageCosts)) //
                            .setScale(0, RoundingMode.HALF_DOWN).longValue();
        }

        realizedCapitalGains.addCapitalGains(Money.of(termCurrency, gain));
        realizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, gainForex));

        movingAverageCost -= averageCosts;
        movingAverageCostForex -= averageCostsForex;
    }

    @Override
    public void finish(CurrencyConverter converter, List<CalculationLineItem> lineItems)
    {
        // calculate the unrealized capital gains in one go (i.e. looking at all
        // ValuationAtEnd objects at once instead of individually inside the
        // #visit method) in order to avoid a) rounding errors and b) splitting
        // up the trails into very many fractions

        String termCurrency = getTermCurrency();
        String securityCurrency = getSecurity().getCurrencyCode();

        var valuationsAtEnd = lineItems.stream() //
                        .filter(item -> item instanceof CalculationLineItem.ValuationAtEnd)
                        .map(item -> (CalculationLineItem.ValuationAtEnd) item) //
                        .toList();

        if (valuationsAtEnd.isEmpty())
        {
            // no holdings at the end of the period -> no unrealized capital
            // gains -> nothing to do
            return;
        }

        LocalDateTime valuationAtEndDate = valuationsAtEnd.get(0).getDateTime();

        Money endValue = valuationsAtEnd.stream().map(
                        item -> item.getSecurityPosition().orElseThrow(IllegalArgumentException::new).calculateValue())
                        .collect(MoneyCollectors.sum(getSecurity().getCurrencyCode()));
        Money convertedEndValue = endValue.with(converter.at(valuationAtEndDate));

        var endAmount = convertedEndValue.getAmount();
        var endAmountForex = endValue.getAmount();

        long gain = endAmount - movingAverageCost;
        long gainForex = 0L;

        // endAmountForex can be zero if there is no holding value at the end
        if (!termCurrency.equals(securityCurrency) && endAmountForex != 0)
        {
            var exchangeRate = BigDecimal.valueOf(endAmount / (double) endAmountForex)
                            .setScale(Values.MC.getPrecision(), Values.MC.getRoundingMode());

            gainForex = BigDecimal.valueOf(movingAverageCostForex) //
                            .multiply(exchangeRate) //
                            .subtract(BigDecimal.valueOf(movingAverageCost)) //
                            .setScale(0, RoundingMode.HALF_DOWN).longValue();
        }

        unrealizedCapitalGains.addCapitalGains(Money.of(termCurrency, gain));
        unrealizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, gainForex));
    }
}
