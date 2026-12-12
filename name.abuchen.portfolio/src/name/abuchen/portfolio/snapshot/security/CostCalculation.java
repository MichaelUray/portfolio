package name.abuchen.portfolio.snapshot.security;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.math.Apportionment;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.snapshot.trail.TrailRecord;

/* package */class CostCalculation extends Calculation
{
    public record CostCalculationResult(long sharesHeld, Money fifoCost, TrailRecord fifoCostTrail, Money netFifoCost,
                    Money movingAverageCost, Money netMovingAverageCost, Money fees, Money taxes,
                    boolean hasMissingTransferBasis)
    {
    }

    private static class LineItem
    {
        private TransactionOwner<?> owner;
        private long shares;
        private long grossAmount;
        private long netAmount;

        private final TrailRecord trail;

        /**
         * Holds the original number of shares (of the transaction). The
         * original shares are needed to calculate fractions if the transaction
         * is split up multiple times
         */
        private final long originalShares;

        public LineItem(TransactionOwner<?> owner, long shares, long grossAmount, long netAmount, TrailRecord trail)
        {
            this.owner = owner;
            this.shares = shares;
            this.grossAmount = grossAmount;
            this.netAmount = netAmount;
            this.trail = trail;
            this.originalShares = shares;
        }

        private void reduce(long quantity)
        {
            if (shares < 0)
            {
                grossAmount -= Apportionment.portionOfShortLot(grossAmount, quantity, -shares);
                netAmount -= Apportionment.portionOfShortLot(netAmount, quantity, -shares);
            }
            else
            {
                double fraction = quantity / (double) shares;
                grossAmount -= Math.round(fraction * grossAmount);
                netAmount -= Math.round(fraction * netAmount);
            }
            shares -= Long.signum(shares) * quantity;
        }
    }

    private final boolean shortCandidate;
    private List<LineItem> fifo = new ArrayList<>();
    private boolean shortLotsOpened;
    private final Map<TransactionOwner<?>, Long> bookedShares = new HashMap<>();
    private final Map<TransactionOwner<?>, Long> missingTransferBasis = new HashMap<>();

    private long movingRelativeCost = 0;
    private long movingRelativeNetCost = 0;
    private long heldShares = 0;

    private long fees;
    private long taxes;

    public CostCalculation()
    {
        this(false);
    }

    CostCalculation(boolean shortCandidate)
    {
        this.shortCandidate = shortCandidate;
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.ValuationAtStart item)
    {
        Money valuation = item.getValue();
        SecurityPosition position = item.getSecurityPosition().orElseThrow(IllegalArgumentException::new);

        long amount = converter.convert(item.getDateTime(), valuation).getAmount();

        TrailRecord trail = TrailRecord.ofPosition(item.getDateTime().toLocalDate(), (Portfolio) item.getOwner(),
                        position);

        if (!getTermCurrency().equals(valuation.getCurrencyCode()))
            trail = trail.convert(Money.of(getTermCurrency(), amount),
                            converter.getRate(item.getDateTime(), valuation.getCurrencyCode()));

        fifo.add(new LineItem(item.getOwner(), position.getShares(), amount, amount, trail));
        if (shortCandidate)
        {
            shortLotsOpened |= position.getShares() < 0;
            bookedShares.merge(item.getOwner(), position.getShares(), Long::sum);
        }
        movingRelativeCost += amount;
        movingRelativeNetCost += amount;
        heldShares += position.getShares();
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.TransactionItem item, PortfolioTransaction t)
    {
        long fee = t.getUnitSum(Unit.Type.FEE, converter).getAmount();
        long tax = t.getUnitSum(Unit.Type.TAX, converter).getAmount();
        fees += fee;
        taxes += tax;

        if (shortCandidate && WeightedPositionProjection.isRoundedToZero(t))
            return;

        switch (t.getType())
        {
            case BUY:
            case DELIVERY_INBOUND:
                if (shortCandidate)
                    apply(1, converter, item, t);
                else
                    buy(converter, item, t);
                break;

            case SELL:
            case DELIVERY_OUTBOUND:
                if (shortCandidate)
                    apply(-1, converter, item, t);
                else
                    sell(item, t);
                break;

            case TRANSFER_IN:
                long moved = t.getShares();

                TransactionOwner<?> source = t.getCrossEntry().getCrossOwner(t);

                // iterate on copy b/c underlying list can be changed
                for (LineItem entry : new ArrayList<>(fifo))
                {
                    if (moved <= 0)
                        break;

                    if (!entry.owner.equals(source))
                        continue;

                    if (entry.shares == 0 || (shortCandidate && entry.shares < 0))
                        continue;

                    long n = Math.min(moved, entry.shares);

                    if (n == entry.shares)
                    {
                        // if all shares are moved, simply re-assign owner of
                        // the shares
                        entry.owner = item.getOwner();
                    }
                    else
                    {
                        long transferredGrossAmount = Math.round(n / (double) entry.shares * entry.grossAmount);
                        long transferredNetAmount = Math.round(n / (double) entry.shares * entry.netAmount);

                        LineItem transfer = new LineItem(item.getOwner(), //
                                        n, //
                                        transferredGrossAmount, //
                                        transferredNetAmount, //
                                        entry.trail.fraction(Money.of(getTermCurrency(), transferredGrossAmount), n,
                                                        entry.originalShares) //
                                                        .transfer(item.getDateTime().toLocalDate(), entry.owner,
                                                                        item.getOwner()));

                        entry.grossAmount -= transferredGrossAmount;
                        entry.netAmount -= transferredNetAmount;
                        entry.shares -= n;

                        fifo.add(fifo.indexOf(entry) + 1, transfer);
                    }

                    moved -= n;
                }

                if (shortLotsOpened && moved < t.getShares())
                    offsetTransferredLots(item);

                if (shortCandidate && moved > 0)
                    moved = moveShortLots(item, source, moved);

                if (moved > 0)
                {
                    if (shortCandidate)
                        missingTransferBasis.merge(item.getOwner(), moved, Long::sum);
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

        if (shortCandidate)
        {
            long change = t.getType().isPurchase() ? t.getShares() : -t.getShares();
            bookedShares.merge(item.getOwner(), change, Long::sum);
        }
    }

    private void buy(CurrencyConverter converter, CalculationLineItem.TransactionItem item, PortfolioTransaction t)
    {
        long grossAmount = t.getMonetaryAmount(converter).getAmount();
        long netAmount = t.getGrossValue(converter).getAmount();

        TrailRecord trail = TrailRecord.ofTransaction(t);
        if (!getTermCurrency().equals(t.getCurrencyCode()))
            trail = trail.convert(Money.of(getTermCurrency(), grossAmount),
                            converter.getRate(t.getDateTime(), t.getCurrencyCode()));

        fifo.add(new LineItem(item.getOwner(), t.getShares(), grossAmount, netAmount, trail));
        movingRelativeCost += grossAmount;
        movingRelativeNetCost += netAmount;
        heldShares += t.getShares();
    }

    private void sell(CalculationLineItem.TransactionItem item, PortfolioTransaction t)
    {
        long sold = t.getShares();

        long remaining = heldShares - sold;
        if (remaining <= 0)
        {
            movingRelativeCost = 0;
            movingRelativeNetCost = 0;
            heldShares = 0;
        }
        else
        {
            movingRelativeCost = Math.round(movingRelativeCost / (double) heldShares * remaining);
            movingRelativeNetCost = Math.round(movingRelativeNetCost / (double) heldShares * remaining);
            heldShares = remaining;
        }

        for (LineItem entry : fifo)
        {
            if (sold <= 0)
                break;

            if (!entry.owner.equals(item.getOwner()))
                continue;

            if (entry.shares == 0)
                continue;

            long n = Math.min(sold, entry.shares);

            entry.grossAmount -= Math.round(n / (double) entry.shares * entry.grossAmount);
            entry.netAmount -= Math.round(n / (double) entry.shares * entry.netAmount);
            entry.shares -= n;

            sold -= n;
        }

        if (sold > 0)
        {
            // FIXME Oops. More sold than bought.
            PortfolioLog.warning(MessageFormat.format(Messages.MsgNegativeHoldingsDuringFIFOCostCalculation,
                            Values.Share.format(sold), t.getSecurity().getName(),
                            Values.DateTime.format(t.getDateTime())));
        }
    }

    /** Buys and sells close opposite positions first; short shares and costs are negative. */
    private void apply(int direction, CurrencyConverter converter, CalculationLineItem.TransactionItem item,
                    PortfolioTransaction t)
    {
        long shares = t.getShares();
        long grossAmount = t.getMonetaryAmount(converter).getAmount();
        long netAmount = t.getGrossValue(converter).getAmount();

        if (direction < 0 && shares == 0 && heldShares == 0)
        {
            movingRelativeCost = 0;
            movingRelativeNetCost = 0;
            return;
        }

        if (heldShares == 0 || Long.signum(heldShares) == direction)
        {
            movingRelativeCost += direction * grossAmount;
            movingRelativeNetCost += direction * netAmount;
            heldShares += direction * shares;
        }
        else
        {
            long held = Math.abs(heldShares);
            long remaining = held - shares;

            if (remaining > 0)
            {
                if (heldShares < 0)
                {
                    // The rounded release equals the basis used for realized gains.
                    movingRelativeCost -= Math.round(movingRelativeCost / (double) held * shares);
                    movingRelativeNetCost -= Math.round(movingRelativeNetCost / (double) held * shares);
                }
                else
                {
                    movingRelativeCost = Math.round(movingRelativeCost / (double) held * remaining);
                    movingRelativeNetCost = Math.round(movingRelativeNetCost / (double) held * remaining);
                }
                heldShares += direction * shares;
            }
            else
            {
                // Excess shares open a position in the opposite direction.
                long rest = -remaining;
                movingRelativeCost = direction * (grossAmount - Apportionment.portion(grossAmount, held, shares));
                movingRelativeNetCost = direction * (netAmount - Apportionment.portion(netAmount, held, shares));
                heldShares = direction * rest;
            }
        }

        long open = shares;
        List<LineItem> candidates = direction > 0 && !shortLotsOpened ? List.of() : fifo;
        for (LineItem entry : candidates)
        {
            if (open <= 0)
                break;

            if (!entry.owner.equals(item.getOwner()))
                continue;

            if (entry.shares == 0 || Long.signum(entry.shares) == direction)
                continue;

            long n = Math.min(open, Math.abs(entry.shares));
            entry.reduce(n);

            open -= n;
        }

        if (direction < 0 && open > 0)
            open -= coveredWithoutTransferBasis(item.getOwner(), shares, open);

        if (open > 0 || (direction > 0 && shares == 0))
        {
            long closed = shares - open;
            long lotGrossAmount = closed == 0 ? grossAmount
                            : grossAmount - Apportionment.portion(grossAmount, closed, shares);
            long lotNetAmount = closed == 0 ? netAmount
                            : netAmount - Apportionment.portion(netAmount, closed, shares);

            TrailRecord trail = TrailRecord.ofTransaction(t);
            if (!getTermCurrency().equals(t.getCurrencyCode()))
                trail = trail.convert(Money.of(getTermCurrency(), grossAmount),
                                converter.getRate(t.getDateTime(), t.getCurrencyCode()));
            trail = trail.fraction(Money.of(getTermCurrency(), lotGrossAmount), open, shares);
            if (direction < 0)
            {
                trail = trail.negate();
                shortLotsOpened = true;
            }

            fifo.add(new LineItem(item.getOwner(), direction * open, direction * lotGrossAmount,
                            direction * lotNetAmount, trail));
        }
    }

    private long coveredWithoutTransferBasis(TransactionOwner<?> depot, long shares, long unmatched)
    {
        long missing = missingTransferBasis.getOrDefault(depot, 0L);
        if (missing == 0)
            return 0;

        // Official ordering can put an inbound transfer before its source lot.
        // Later sales of those shares lack a FIFO basis; only the uncovered part opens a short.
        long covered = Math.min(shares, Math.max(0, bookedShares.getOrDefault(depot, 0L)));
        long ignored = Math.min(missing, Math.max(0, covered - (shares - unmatched)));
        missingTransferBasis.put(depot, missing - ignored);
        return ignored;
    }

    private void offsetTransferredLots(CalculationLineItem.TransactionItem transfer)
    {
        var owner = transfer.getOwner();
        var shorts = fifo.stream().filter(lot -> lot.shares < 0 && lot.owner.equals(owner)).toList();
        if (shorts.isEmpty())
            return;

        var longs = fifo.stream().filter(lot -> lot.shares > 0 && lot.owner.equals(owner)).toList();
        int shortIndex = 0;
        int longIndex = 0;
        while (shortIndex < shorts.size() && longIndex < longs.size())
        {
            var shortLot = shorts.get(shortIndex);
            var longLot = longs.get(longIndex);
            long shares = Math.min(-shortLot.shares, longLot.shares);
            shortLot.reduce(shares);
            longLot.reduce(shares);

            if (shortLot.shares == 0)
                shortIndex++;
            if (longLot.shares == 0)
                longIndex++;
        }
    }

    /**
     * Transfers open short-lot portions from the destination back to the source.
     *
     * @return shares without a matching lot
     */
    private long moveShortLots(CalculationLineItem.TransactionItem item, TransactionOwner<?> source, long moved)
    {
        // iterate on copy b/c underlying list can be changed
        for (LineItem entry : new ArrayList<>(fifo))
        {
            if (moved <= 0)
                break;

            if (entry.shares >= 0 || !entry.owner.equals(item.getOwner()))
                continue;

            long lotShares = Math.abs(entry.shares);
            long n = Math.min(moved, lotShares);

            if (n == lotShares)
            {
                entry.owner = source;
            }
            else
            {
                long transferredGrossAmount = Apportionment.portionOfShortLot(entry.grossAmount, n, lotShares);
                long transferredNetAmount = Apportionment.portionOfShortLot(entry.netAmount, n, lotShares);

                LineItem transfer = new LineItem(source, -n, transferredGrossAmount, transferredNetAmount,
                                entry.trail.fraction(Money.of(getTermCurrency(), transferredGrossAmount), n,
                                                Math.abs(entry.originalShares))
                                                .transfer(item.getDateTime().toLocalDate(), entry.owner, source));

                entry.grossAmount -= transferredGrossAmount;
                entry.netAmount -= transferredNetAmount;
                entry.shares += n;

                fifo.add(fifo.indexOf(entry) + 1, transfer);
            }

            moved -= n;
        }

        return moved;
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.TransactionItem item, AccountTransaction t)
    {
        switch (t.getType())
        {
            case TAXES:
                taxes += converter.convert(t.getDateTime(), t.getMonetaryAmount()).getAmount();
                break;
            case TAX_REFUND:
                taxes -= converter.convert(t.getDateTime(), t.getMonetaryAmount()).getAmount();
                break;
            case FEES:
                fees += converter.convert(t.getDateTime(), t.getMonetaryAmount()).getAmount();
                break;
            case FEES_REFUND:
                fees -= converter.convert(t.getDateTime(), t.getMonetaryAmount()).getAmount();
                break;
            default:
        }
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.DividendPayment t)
    {
        var tx = t.getTransaction().orElseThrow(IllegalArgumentException::new);
        fees += tx.getUnitSum(Unit.Type.FEE, converter).getAmount();
        taxes += tx.getUnitSum(Unit.Type.TAX, converter).getAmount();

        t.setFifoCost(getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED));
        t.setMovingAverageCost(getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED));
        t.setTotalShares(getSharesHeld());
    }

    public CostCalculationResult getResult()
    {
        return new CostCalculationResult(getSharesHeld(), getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED),
                        getFifoCostTrail(), getCost(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED),
                        getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED), getFees(), getTaxes(),
                        !missingTransferBasis.isEmpty());
    }

    public TrailRecord getFifoCostTrail()
    {
        if (!shortCandidate)
            return TrailRecord.of(fifo.stream().filter(entry -> entry.grossAmount > 0) //
                            .map(entry -> entry.trail.fraction(Money.of(getTermCurrency(), entry.grossAmount),
                                            entry.shares, entry.originalShares))
                            .toList());

        return TrailRecord.of(fifo.stream().filter(entry -> entry.grossAmount != 0) //
                        .map(entry -> entry.trail.fraction(Money.of(getTermCurrency(), entry.grossAmount),
                                        Math.abs(entry.shares), Math.abs(entry.originalShares)))
                        .toList());
    }

    private long getSharesHeld()
    {
        long shares = 0;
        for (LineItem entry : fifo)
            shares += entry.shares;
        return shares;
    }

    public Money getFees()
    {
        return Money.of(getTermCurrency(), fees);
    }

    public Money getTaxes()
    {
        return Money.of(getTermCurrency(), taxes);
    }

    public Money getCost(CostMethod method, TaxesAndFees taxesAndFees)
    {
        return Money.of(getTermCurrency(), switch (method)
        {
            case FIFO -> sumFifo(taxesAndFees);
            case MOVING_AVERAGE -> taxesAndFees.isIncluded() ? movingRelativeCost : movingRelativeNetCost;
        });
    }

    private long sumFifo(TaxesAndFees taxesAndFees)
    {
        long cost = 0;
        for (LineItem entry : fifo)
            cost += taxesAndFees.isIncluded() ? entry.grossAmount : entry.netAmount;
        return cost;
    }
}
