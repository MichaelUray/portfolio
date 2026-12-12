package name.abuchen.portfolio.snapshot.security;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.math.Apportionment;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.ExchangeRate;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.snapshot.trail.TrailRecord;

/* package */class CapitalGainsCalculation extends AbstractCapitalGainsCalculation
{
    private static class LineItem
    {
        private long shares;
        private LocalDate date;

        /**
         * Lot cost basis in the term (reporting) currency.
         */
        private long value;

        /**
         * Lot cost basis in the security's currency. Carried alongside
         * {@link #value} so that the currency component can be derived from the
         * exchange rate recorded on the transaction rather than the historic
         * day rate of the exchange-rate provider - matching the moving-average
         * sibling and {@code CostCalculation}.
         */
        private long valueForex;

        private final TrailRecord trail;

        /**
         * Trail for {@link #valueForex}, i.e. the cost basis in the security's
         * currency.
         */
        private final TrailRecord forexTrail;

        /**
         * Holds the original number of shares (of the transaction). The
         * original shares are needed to calculate fractions if the transaction
         * is split up multiple times
         */
        private final long originalShares;

        private final CalculationLineItem source;

        public LineItem(long shares, LocalDate date, long value, long valueForex, TrailRecord trail,
                        TrailRecord forexTrail, CalculationLineItem source)
        {
            this.shares = shares;
            this.date = Objects.requireNonNull(date);
            this.value = value;
            this.valueForex = valueForex;
            this.trail = trail;
            this.forexTrail = forexTrail;
            this.originalShares = shares;
            this.source = source;
        }
    }

    private List<LineItem> fifo = new ArrayList<>();
    private boolean shortLotsOpened;

    private final TaxesAndFees taxesAndFees;
    private final boolean shortCandidate;

    /**
     * Measures gains against the cost basis with or without the taxes and fees
     * embedded in a trade. {@link TaxesAndFees#NOT_INCLUDED} is the basis
     * {@link name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot} needs,
     * because it carries fees and taxes as separate terms of its breakdown and
     * would otherwise subtract them twice.
     */
    public CapitalGainsCalculation(TaxesAndFees taxesAndFees, boolean shortCandidate)
    {
        this.taxesAndFees = taxesAndFees;
        this.shortCandidate = shortCandidate;
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.ValuationAtStart valuation)
    {
        SecurityPosition position = valuation.getSecurityPosition().orElseThrow(IllegalArgumentException::new);

        // the valuation is expressed in the security's currency
        Money valueForex = valuation.getValue();
        Money converted = valueForex.with(converter.at(valuation.getDateTime()));

        // the valuation carries no transaction exchange rate, hence the
        // historic conversion at that date is correct for the term-currency
        // basis

        TrailRecord forexTrail = TrailRecord.ofPosition(valuation.getDateTime().toLocalDate(),
                        (Portfolio) valuation.getOwner(), position);
        TrailRecord trail = forexTrail;
        if (!valueForex.getCurrencyCode().equals(converter.getTermCurrency()))
            trail = trail.convert(converted, converter.getRate(valuation.getDateTime(), valueForex.getCurrencyCode()));

        fifo.add(new LineItem(position.getShares(), valuation.getDateTime().toLocalDate(), converted.getAmount(),
                        valueForex.getAmount(), trail, forexTrail, valuation));
        shortLotsOpened |= shortCandidate && position.getShares() < 0;
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.TransactionItem transactionItem,
                    PortfolioTransaction t)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = t.getSecurity().getCurrencyCode();

        // the lot basis: the gross value leaves out the taxes and fees embedded
        // in the trade, the monetary amount takes them in. The selection applies
        // to both legs of a trade - a sale's gross value is the proceeds
        // *before* the charges are deducted, so relieving a fee-inclusive lot
        // against it would book the charges as a gain
        var basis = taxesAndFees.isIncluded() ? t.getMonetaryAmount() : t.getGrossValue();

        // prefer the exchange rate recorded on the transaction (via
        // getGrossValue/getMonetaryAmount(converter)) over the historic day rate
        // of the exchange-rate provider, in both the term and the security
        // currency
        var termBasis = taxesAndFees.isIncluded() ? t.getMonetaryAmount(converter) : t.getGrossValue(converter);
        var forexBasis = taxesAndFees.isIncluded() ? t.getMonetaryAmount(converter.with(securityCurrency))
                        : t.getGrossValue(converter.with(securityCurrency));

        // asGrossValue adds the "without taxes and fees" step only when the
        // basis differs from the transaction's own amount, hence it collapses
        // to nothing under TaxesAndFees.INCLUDED

        TrailRecord txTrail = TrailRecord.ofTransaction(t).asGrossValue(basis);
        if (!basis.getCurrencyCode().equals(termCurrency))
            txTrail = txTrail.convert(termBasis, impliedRate(basis, termBasis, t.getDateTime().toLocalDate()));

        if (shortCandidate && WeightedPositionProjection.isRoundedToZero(t))
        {
            // The booking amount still contributes to realized gains when no shares remain.
            var flow = t.getType().isPurchase() ? txTrail.negate() : txTrail;
            realizedCapitalGains.addCapitalGains(flow.getValue());
            realizedCapitalGains.addCapitalGainsTrail(flow);
            return;
        }

        TrailRecord forexTxTrail = TrailRecord.ofTransaction(t).asGrossValue(basis);
        if (!basis.getCurrencyCode().equals(securityCurrency))
            forexTxTrail = forexTxTrail.convert(forexBasis,
                            impliedRate(basis, forexBasis, t.getDateTime().toLocalDate()));

        switch (t.getType())
        {
            case BUY:
            case DELIVERY_INBOUND:
                apply(1, transactionItem, t, termBasis.getAmount(), forexBasis.getAmount(), txTrail, forexTxTrail);
                break;

            case SELL:
            case DELIVERY_OUTBOUND:
                apply(-1, transactionItem, t, termBasis.getAmount(), forexBasis.getAmount(), txTrail, forexTxTrail);
                break;

            case TRANSFER_IN:
                long moved = t.getShares();

                TransactionOwner<?> source = t.getCrossEntry().getCrossOwner(t);

                // iterate on copy b/c underlying list can be changed
                for (LineItem entry : new ArrayList<>(fifo))
                {
                    if (moved <= 0)
                        break;

                    if (!entry.source.getOwner().equals(source))
                        continue;

                    if (entry.shares == 0 || (shortCandidate && entry.shares < 0))
                        continue;

                    long n = Math.min(moved, entry.shares);

                    long transferredValue = Math.round(n / (double) entry.shares * entry.value);
                    long transferredValueForex = Math.round(n / (double) entry.shares * entry.valueForex);
                    LineItem transfer = new LineItem(n, t.getDateTime().toLocalDate(), transferredValue,
                                    transferredValueForex, //
                                    entry.trail.fraction( //
                                                    Money.of(termCurrency, transferredValue), //
                                                    n, //
                                                    entry.originalShares //
                                    ).transfer(t.getDateTime().toLocalDate(), entry.source.getOwner(),
                                                    transactionItem.getOwner()),
                                    entry.forexTrail.fraction( //
                                                    Money.of(securityCurrency, transferredValueForex), //
                                                    n, //
                                                    entry.originalShares //
                                    ).transfer(t.getDateTime().toLocalDate(), entry.source.getOwner(),
                                                    transactionItem.getOwner()),
                                    transactionItem);

                    if (n == entry.shares)
                    {
                        fifo.add(fifo.indexOf(entry) + 1, transfer);
                        fifo.remove(entry);
                    }
                    else
                    {
                        entry.value -= transferredValue;
                        entry.valueForex -= transferredValueForex;
                        entry.shares -= n;

                        fifo.add(fifo.indexOf(entry) + 1, transfer);
                    }

                    moved -= n;
                }

                if (shortLotsOpened && moved < t.getShares())
                    offsetTransferredLots(transactionItem);

                if (shortCandidate && moved > 0)
                    moved = moveShortLots(t, transactionItem, moved);

                if (moved > 0)
                {
                    // FIXME Oops. More moved than available.
                    PortfolioLog.warning(MessageFormat.format(Messages.MsgNegativeHoldingsDuringFIFOCostCalculation,
                                    Values.Share.format(moved), t.getSecurity().getName(),
                                    Values.DateTime.format(t.getDateTime())));
                }

                break;

            case TRANSFER_OUT:
                // ignore -> handled via TRANSFER_IN
                break;
            default:
                throw new UnsupportedOperationException();
        }
    }

    /** Opposite lots close within one portfolio; zero crossings split amounts by share count. */
    private void apply(int direction, CalculationLineItem.TransactionItem transactionItem, PortfolioTransaction t,
                    long value, long valueForex, TrailRecord txTrail, TrailRecord forexTxTrail)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = t.getSecurity().getCurrencyCode();

        long remaining = t.getShares();
        long used = 0;
        long usedForex = 0;

        List<LineItem> candidates = direction > 0 && !shortLotsOpened ? List.of() : fifo;
        for (LineItem item : candidates) // NOSONAR
        {
            if (item.shares == 0 || (shortCandidate && Long.signum(item.shares) == direction))
                continue;

            if (!item.source.getOwner().equals(transactionItem.getOwner()))
                continue;

            if (remaining <= 0)
                break;

            long lotShares = shortCandidate ? trailShares(item.shares) : item.shares;
            long closedShares = Math.min(remaining, lotShares);
            long start = shortCandidate && item.shares < 0
                            ? Apportionment.portionOfShortLot(item.value, closedShares, lotShares)
                            : Math.round((double) closedShares / lotShares * item.value);
            long startForex = shortCandidate && item.shares < 0
                            ? Apportionment.portionOfShortLot(item.valueForex, closedShares, lotShares)
                            : Math.round((double) closedShares / lotShares * item.valueForex);
            long matchedShares = t.getShares() - remaining + closedShares;
            long end = shortCandidate ? Apportionment.portion(value, matchedShares, t.getShares()) - used
                            : Math.round((double) closedShares / t.getShares() * value);
            long endForex = shortCandidate
                            ? Apportionment.portion(valueForex, matchedShares, t.getShares()) - usedForex
                            : Math.round((double) closedShares / t.getShares() * valueForex);

            TrailRecord startTrail = item.trail.fraction(Money.of(termCurrency, start), closedShares,
                            trailShares(item.originalShares));

            long forexGain = 0L;
            TrailRecord forexGainTrail = TrailRecord.empty();

            // A worthless delivery has no exchange rate.
            if (!termCurrency.equals(securityCurrency) && valueForex != 0)
            {
                // The amount ratio gives the booked rate in the reporting currency.

                BigDecimal exchangeRate = BigDecimal.valueOf(value).divide(BigDecimal.valueOf(valueForex), Values.MC);

                long relievedForexInTerm = BigDecimal.valueOf(startForex).multiply(exchangeRate)
                                .setScale(0, RoundingMode.HALF_DOWN).longValue();
                forexGain = relievedForexInTerm - start;

                forexGainTrail = item.forexTrail
                                .fraction(Money.of(securityCurrency, startForex), closedShares,
                                                trailShares(item.originalShares))
                                .convert(Money.of(termCurrency, relievedForexInTerm),
                                                new ExchangeRate(t.getDateTime().toLocalDate(), exchangeRate))
                                .subtract(startTrail);
            }

            // Covering a short makes both the purchase amount and released cost basis negative.
            TrailRecord endTrail = txTrail.fraction(Money.of(termCurrency, end), closedShares, t.getShares());
            if (direction > 0)
                endTrail = endTrail.negate();

            realizedCapitalGains.addCapitalGains(Money.of(termCurrency, -direction * end - start));
            realizedCapitalGains.addCapitalGainsTrail(endTrail.subtract(startTrail));
            realizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, forexGain));
            realizedCapitalGains.addForexCapitalGainsTrail(forexGainTrail);

            item.shares += direction * closedShares;
            item.value -= start;
            item.valueForex -= startForex;

            remaining -= closedShares;
            used += end;
            usedForex += endForex;
        }

        if (!shortCandidate && direction < 0)
        {
            if (remaining > 0)
                PortfolioLog.warning(MessageFormat.format(Messages.MsgNegativeHoldingsDuringFIFOCostCalculation,
                                Values.Share.format(remaining), t.getSecurity().getName(),
                                Values.DateTime.format(t.getDateTime())));
            return;
        }

        if (remaining > 0 || (direction > 0 && t.getShares() == 0))
        {
            // Assign the unsplit remainder to the opening leg.

            long lotValue = value - used;
            long lotValueForex = valueForex - usedForex;

            TrailRecord trail = txTrail.fraction(Money.of(termCurrency, lotValue), remaining, t.getShares());
            TrailRecord forexTrail = forexTxTrail.fraction(Money.of(securityCurrency, lotValueForex), remaining,
                            t.getShares());

            if (direction < 0)
            {
                trail = trail.negate();
                forexTrail = forexTrail.negate();
                shortLotsOpened = true;
            }

            fifo.add(new LineItem(direction * remaining, t.getDateTime().toLocalDate(), direction * lotValue,
                            direction * lotValueForex, trail, forexTrail, transactionItem));
        }
    }

    private long trailShares(long shares)
    {
        return shortCandidate ? Math.abs(shares) : shares;
    }

    private void offsetTransferredLots(CalculationLineItem.TransactionItem transfer)
    {
        var owner = transfer.getOwner();
        var shorts = fifo.stream().filter(lot -> lot.shares < 0 && lot.source.getOwner().equals(owner)).toList();
        if (shorts.isEmpty())
            return;

        var longs = fifo.stream().filter(lot -> lot.shares > 0 && lot.source.getOwner().equals(owner)).toList();
        int shortIndex = 0;
        int longIndex = 0;
        while (shortIndex < shorts.size() && longIndex < longs.size())
        {
            var shortLot = shorts.get(shortIndex);
            var longLot = longs.get(longIndex);
            long shares = Math.min(-shortLot.shares, longLot.shares);

            realizeTransferredLots(transfer, shortLot, longLot, shares);

            if (shortLot.shares == 0)
                shortIndex++;
            if (longLot.shares == 0)
                longIndex++;
        }
    }

    private void realizeTransferredLots(CalculationLineItem.TransactionItem transfer, LineItem shortLot,
                    LineItem longLot, long shares)
    {
        String term = getTermCurrency();
        String currency = getSecurity().getCurrencyCode();
        long proceeds = Apportionment.portionOfShortLot(shortLot.value, shares, -shortLot.shares);
        long cost = Math.round(shares / (double) longLot.shares * longLot.value);
        long shortForex = Apportionment.portionOfShortLot(shortLot.valueForex, shares, -shortLot.shares);
        long longForex = Math.round(shares / (double) longLot.shares * longLot.valueForex);

        var shortTrail = shortLot.trail.fraction(Money.of(term, proceeds), shares, -shortLot.originalShares);
        var longTrail = longLot.trail.fraction(Money.of(term, cost), shares, longLot.originalShares);
        realizedCapitalGains.addCapitalGains(Money.of(term, -proceeds - cost));
        realizedCapitalGains.addCapitalGainsTrail(longTrail.negate().subtract(shortTrail));

        // Cover transferred lots at their historical purchase price.
        if (!term.equals(currency) && longLot.valueForex != 0)
        {
            var rate = BigDecimal.valueOf(longLot.value).divide(BigDecimal.valueOf(longLot.valueForex), Values.MC);
            long converted = BigDecimal.valueOf(shortForex).multiply(rate).setScale(0, RoundingMode.HALF_DOWN)
                            .longValue();
            var forexTrail = shortLot.forexTrail
                            .fraction(Money.of(currency, shortForex), shares, -shortLot.originalShares)
                            .convert(Money.of(term, converted),
                                            new ExchangeRate(transfer.getDateTime().toLocalDate(), rate));
            realizedCapitalGains.addForexCaptialGains(Money.of(term, converted - proceeds));
            realizedCapitalGains.addForexCapitalGainsTrail(forexTrail.subtract(shortTrail));
        }

        shortLot.shares += shares;
        shortLot.value -= proceeds;
        shortLot.valueForex -= shortForex;
        longLot.shares -= shares;
        longLot.value -= cost;
        longLot.valueForex -= longForex;
    }

    /**
     * Transfers open short-lot portions from the destination back to the source.
     *
     * @return shares without a matching lot
     */
    private long moveShortLots(PortfolioTransaction t, CalculationLineItem.TransactionItem transactionItem, long moved)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = t.getSecurity().getCurrencyCode();
        LocalDate date = t.getDateTime().toLocalDate();

        var target = transactionItem.getOwner();
        var source = (Portfolio) t.getCrossEntry().getCrossOwner(t);
        var sourceItem = CalculationLineItem.of(source,
                        (PortfolioTransaction) t.getCrossEntry().getCrossTransaction(t));

        // iterate on copy b/c underlying list can be changed
        for (LineItem entry : new ArrayList<>(fifo))
        {
            if (moved <= 0)
                break;

            if (entry.shares >= 0 || !entry.source.getOwner().equals(target))
                continue;

            long lotShares = Math.abs(entry.shares);
            long n = Math.min(moved, lotShares);

            long transferredValue = Apportionment.portionOfShortLot(entry.value, n, lotShares);
            long transferredValueForex = Apportionment.portionOfShortLot(entry.valueForex, n, lotShares);

            LineItem transfer = new LineItem(-n, date, transferredValue, transferredValueForex,
                            entry.trail.fraction(Money.of(termCurrency, transferredValue), n,
                                            Math.abs(entry.originalShares)).transfer(date, target, source),
                            entry.forexTrail.fraction(Money.of(securityCurrency, transferredValueForex), n,
                                            Math.abs(entry.originalShares)).transfer(date, target, source),
                            sourceItem);

            if (n < lotShares)
            {
                entry.value -= transferredValue;
                entry.valueForex -= transferredValueForex;
                entry.shares += n;
            }

            fifo.add(fifo.indexOf(entry) + 1, transfer);

            if (n == lotShares)
                fifo.remove(entry);

            moved -= n;
        }

        return moved;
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

        List<CalculationLineItem.ValuationAtEnd> valuationsAtEnd = lineItems.stream()
                        .filter(item -> item instanceof CalculationLineItem.ValuationAtEnd)
                        .map(item -> (CalculationLineItem.ValuationAtEnd) item) //
                        .collect(Collectors.toList());

        if (valuationsAtEnd.isEmpty())
        {
            // no holdings at the end of the period -> no unrealized capital
            // gains -> nothing to do

            // log warning message in case there are no holdings but unmatched
            // transactions

            long value = fifo.stream().mapToLong(item -> item.value).sum();
            if (value != 0)
            {
                PortfolioLog.warning(MessageFormat.format(Messages.MsgNegativeHoldingsDuringFIFOCostCalculation,
                                Values.Money.format(Money.of(termCurrency, value)), getSecurity().getName(),
                                fifo.stream().map(item -> Values.Date.format(item.date))
                                                .collect(Collectors.joining(",")))); //$NON-NLS-1$
            }

            return;
        }

        squashForexValuationsAtStart(converter);

        // starting valuation (based on open line items)

        long start = fifo.stream().mapToLong(item -> item.value).sum();
        long startForex = fifo.stream().mapToLong(item -> item.valueForex).sum();

        TrailRecord startTrail = TrailRecord.of(fifo.stream() //
                        .filter(item -> item.shares != 0)
                        .map(item -> item.trail.fraction(Money.of(termCurrency, item.value), trailShares(item.shares),
                                        trailShares(item.originalShares)))
                        .collect(Collectors.toList()));

        TrailRecord startForexTrail = TrailRecord.of(fifo.stream() //
                        .filter(item -> item.shares != 0)
                        .map(item -> item.forexTrail.fraction(Money.of(securityCurrency, item.valueForex),
                                        trailShares(item.shares), trailShares(item.originalShares)))
                        .collect(Collectors.toList()));

        // end value (based on the security positions)

        LocalDateTime valuationAtEndDate = valuationsAtEnd.get(0).getDateTime();

        Money endValue = valuationsAtEnd.stream().map(
                        item -> item.getSecurityPosition().orElseThrow(IllegalArgumentException::new).calculateValue())
                        .collect(MoneyCollectors.sum(getSecurity().getCurrencyCode()));
        TrailRecord endTrail = TrailRecord.of(valuationsAtEnd.stream()
                        .map(item -> TrailRecord.ofPosition(valuationAtEndDate.toLocalDate(),
                                        (Portfolio) item.getOwner(),
                                        item.getSecurityPosition().orElseThrow(IllegalArgumentException::new)))
                        .collect(Collectors.toList()));

        // the valuation at the end carries no transaction exchange rate, hence
        // the historic conversion at that date is correct

        Money convertedEndValue = endValue.with(converter.at(valuationAtEndDate));
        if (!endValue.getCurrencyCode().equals(converter.getTermCurrency()))
            endTrail = endTrail.convert(convertedEndValue,
                            converter.getRate(valuationAtEndDate, endValue.getCurrencyCode()));

        long end = convertedEndValue.getAmount();
        long endForex = endValue.getAmount();
        long forexGain = 0L;
        TrailRecord forexGainTrail = TrailRecord.empty();

        // endForex can be zero if there is no holding value at the end
        if (!termCurrency.equals(securityCurrency) && endForex != 0)
        {
            // calculate currency gains as the accumulated cost basis of the
            // still-open lots in the security currency, valued at the closing
            // exchange rate, less the accumulated cost basis in the term
            // currency - mirroring the realized calculation, but with the
            // closing valuation providing the rate

            BigDecimal exchangeRate = BigDecimal.valueOf(end).divide(BigDecimal.valueOf(endForex), Values.MC);

            long forexInTerm = BigDecimal.valueOf(startForex).multiply(exchangeRate).setScale(0, RoundingMode.HALF_DOWN)
                            .longValue();
            forexGain = forexInTerm - start;

            forexGainTrail = startForexTrail
                            .convert(Money.of(termCurrency, forexInTerm),
                                            new ExchangeRate(valuationAtEndDate.toLocalDate(), exchangeRate))
                            .subtract(startTrail);
        }

        unrealizedCapitalGains.addCapitalGains(Money.of(termCurrency, end - start));
        unrealizedCapitalGains.addCapitalGainsTrail(endTrail.subtract(startTrail));
        unrealizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, forexGain));
        unrealizedCapitalGains.addForexCapitalGainsTrail(forexGainTrail);

        fifo.clear();
    }

    /**
     * Derives the exchange rate implied by two amounts (from {@code from} to
     * {@code to}). Used to label the conversion step of a trail so that the
     * rate shown is the one actually applied to the value rather than the
     * historic day rate.
     */
    private static ExchangeRate impliedRate(Money from, Money to, LocalDate date)
    {
        BigDecimal rate = from.getAmount() == 0 ? BigDecimal.ONE
                        : BigDecimal.valueOf(to.getAmount()).divide(BigDecimal.valueOf(from.getAmount()), Values.MC);
        return new ExchangeRate(date, rate);
    }

    private void squashForexValuationsAtStart(CurrencyConverter converter)
    {
        // squash multiple ValuationsAtStart iff
        // - valuation is done in forex (to have only one currency conversion
        // instead of multiple)
        // - valuation is not modified, i.e. has not been (partially) matched
        // with a sale transaction

        if (getSecurity().getCurrencyCode().equals(getTermCurrency()))
            return;

        List<LineItem> itemsToSquash = fifo.stream()
                        .filter(item -> item.source instanceof CalculationLineItem.ValuationAtStart)
                        .filter(item -> item.shares == item.originalShares) //
                        .collect(Collectors.toList());

        if (itemsToSquash.size() < 2)
            return;

        LocalDateTime valuationAtStartDate = itemsToSquash.get(0).source.getDateTime();

        long shares = itemsToSquash.stream().mapToLong(item -> item.shares).sum();

        Money value = itemsToSquash.stream()
                        .map(item -> item.source.getSecurityPosition().orElseThrow(IllegalArgumentException::new)
                                        .calculateValue())
                        .collect(MoneyCollectors.sum(getSecurity().getCurrencyCode()));
        Money converted = value.with(converter.at(valuationAtStartDate));

        TrailRecord forexTrail = TrailRecord.of(itemsToSquash.stream()
                        .map(item -> TrailRecord.ofPosition(valuationAtStartDate.toLocalDate(),
                                        (Portfolio) item.source.getOwner(),
                                        item.source.getSecurityPosition().orElseThrow(IllegalArgumentException::new)))
                        .collect(Collectors.toList()));

        TrailRecord trail = forexTrail.convert(converted,
                        converter.getRate(valuationAtStartDate, value.getCurrencyCode()));

        LineItem replacement = new LineItem(shares, valuationAtStartDate.toLocalDate(), converted.getAmount(),
                        value.getAmount(), trail, forexTrail, null);

        fifo.removeAll(itemsToSquash);
        fifo.add(0, replacement);
    }
}
