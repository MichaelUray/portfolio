package name.abuchen.portfolio.snapshot.trades;

import java.io.Serializable;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.stream.LongStream;

import com.google.common.annotations.VisibleForTesting;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.math.Apportionment;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ShortCandidates;
import name.abuchen.portfolio.snapshot.filter.ReadOnlyClient;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.snapshot.security.SnapshotCache;

public class TradeCollector
{
    public static final Comparator<TransactionPair<?>> BY_DATE_AND_TYPE = new ByDateAndType();

    /**
     * Sorts transaction by date and then by type. First come inbound types
     * (purchase, inbound delivery), then transfers, and finally outbound types
     * (sell, outbound delivery) to make sure that trades closed on the same day
     * are matched.<br/>
     * Transfers are sorted into the middle to ensure that purchases are
     * processed before transfers (for example if the users purchases and then
     * transfers on the same day).
     */
    public static final class ByDateAndType implements Comparator<TransactionPair<?>>, Serializable
    {
        private static final long serialVersionUID = 1L;

        @Override
        public int compare(TransactionPair<?> t1, TransactionPair<?> t2)
        {
            var dt1 = t1.getTransaction().getDateTime();
            var dt2 = t2.getTransaction().getDateTime();

            // the date differs, just sort by date (no need to check types)
            if (dt1.getYear() != dt2.getYear() || dt1.getMonth() != dt2.getMonth()
                            || dt1.getDayOfMonth() != dt2.getDayOfMonth())
                return dt1.compareTo(dt2);

            var hasTime1 = dt1.getHour() != 0 || dt1.getMinute() != 0;
            var hasTime2 = dt2.getHour() != 0 || dt2.getMinute() != 0;

            // if both transactions have a time, then sort by time
            if (hasTime1 && hasTime2)
                return dt1.compareTo(dt2);

            // otherwise sort: inbounds, transfers, outbounds
            return Integer.compare(getSortOrder(t1), getSortOrder(t2));
        }

        /**
         * Returns 1 for inbound types (purchase, inbound delivery), 2 for
         * transfers, and 3 for outbound types
         */
        private int getSortOrder(TransactionPair<?> pair)
        {
            if (pair.getTransaction() instanceof PortfolioTransaction tx)
            {
                if (tx.getType() == PortfolioTransaction.Type.TRANSFER_IN
                                || tx.getType() == PortfolioTransaction.Type.TRANSFER_OUT)
                    return 2;

                return tx.getType().isPurchase() ? 1 : 3;
            }
            else if (pair.getTransaction() instanceof AccountTransaction tx)
            {
                if (tx.getType() == AccountTransaction.Type.TRANSFER_IN
                                || tx.getType() == AccountTransaction.Type.TRANSFER_OUT)
                    return 2;

                return tx.getType().isDebit() ? 1 : 3;
            }
            else
            {
                throw new IllegalArgumentException(pair.getTransaction().getClass().getName());
            }
        }
    }

    private final Client client;
    private final CurrencyConverter converter;
    private final TradeGrouping grouping;
    private final SnapshotCache snapshotCache;

    public TradeCollector(Client client, CurrencyConverter converter, TradeGrouping grouping,
                    SnapshotCache snapshotCache)
    {
        this.client = client;
        this.converter = converter;
        this.grouping = grouping;
        this.snapshotCache = snapshotCache;
    }

    /**
     * Creates a collector for tests and for the one-off collection of trades:
     * it groups trades as {@link TradeGrouping#COMBINED} and uses a private
     * {@link SnapshotCache} that is shared with nobody.
     */
    @VisibleForTesting
    public TradeCollector(Client client, CurrencyConverter converter)
    {
        this(client, converter, TradeGrouping.COMBINED, new SnapshotCache());
    }

    public Optional<ShortCandidates.LegacySplitBalance> getPossibleLegacySplitRounding(Security security)
    {
        return ShortCandidates.classify(security, security.getTransactions(ReadOnlyClient.unwrap(client))).warning();
    }

    public List<Trade> collect(Security security) throws TradeCollectorException
    {
        List<TransactionPair<?>> transactions = security.getTransactions(client);
        var original = ReadOnlyClient.unwrap(client);
        boolean shortCandidate = ShortCandidates.classify(security,
                        original == client ? transactions : security.getTransactions(original)).candidate();

        var projection = shortCandidate ? new WeightedPositionProjection(client, security::equals) : null;
        boolean projected = projection != null && projection.hasAdjustments();
        if (projected)
            transactions = projectedTransactions(security, projection);

        Collections.sort(transactions, BY_DATE_AND_TYPE);

        List<Trade> trades = new ArrayList<>();
        Map<Portfolio, List<TransactionPair<PortfolioTransaction>>> openTransactions = new HashMap<>();

        for (TransactionPair<?> txp : transactions)
        {
            if (!(txp.getTransaction() instanceof PortfolioTransaction))
                continue;

            @SuppressWarnings("unchecked")
            TransactionPair<PortfolioTransaction> pair = (TransactionPair<PortfolioTransaction>) txp;

            Portfolio portfolio = (Portfolio) txp.getOwner();
            PortfolioTransaction t = (PortfolioTransaction) txp.getTransaction();
            List<TransactionPair<PortfolioTransaction>> openList = openTransactions.computeIfAbsent(portfolio, p -> new ArrayList<>());

            if (WeightedPositionProjection.isRoundedToZero(t))
            {
                if (t.getAmount() != 0 || t.getUnits().findAny().isPresent())
                    trades.add(Trade.forRoundedCash(pair, WeightedPositionProjection.isShortCash(t)));
                continue;
            }

            Type type = t.getType();
            switch (type)
            {
                case BUY, DELIVERY_INBOUND:
                case SELL, DELIVERY_OUTBOUND:
                    boolean sameDirection = shortCandidate
                                    ? firstHolding(openList).map(lot -> lot.getTransaction().getType().isPurchase()
                                                    == type.isPurchase()).orElse(true)
                                    : openList.isEmpty() || openList.getFirst().getTransaction().getType().isPurchase()
                                                    == type.isPurchase();
                    if (sameDirection)
                        openList.add(pair);
                    else
                        trades.addAll(createNewTrades(openTransactions, pair, shortCandidate));
                    break;

                case TRANSFER_IN:
                    if (!projected || t.getShares() != 0)
                        moveOpenTransaction(openTransactions, pair, trades, shortCandidate);
                    break;

                case TRANSFER_OUT:
                    // ignore -> handled via TRANSFER_IN
                    break;

                default:
                    throw new IllegalArgumentException("unsupported type " + type); //$NON-NLS-1$

            }
        }

        // create open trades out of the remaining

        for (Entry<Portfolio, List<TransactionPair<PortfolioTransaction>>> entry : openTransactions.entrySet())
        {
            List<TransactionPair<PortfolioTransaction>> position = entry.getValue();

            if (position.isEmpty())
                continue;

            if (grouping == TradeGrouping.PER_LOT)
            {
                // one trade per open lot. Note: the portfolio is taken from the
                // key of the map, i.e. the portfolio whose open positions are
                // drained, and *not* from the transaction pair: after a
                // transfer, the pair still reports the portfolio the lot has
                // been transferred away from

                for (var lot : position)
                {
                    var newTrade = new Trade(security, entry.getKey(), lot.getTransaction().getShares(),
                                    shortCandidate ? tradeDirection(lot) : Trade.Direction.INFERRED);
                    newTrade.setStart(lot.getTransaction().getDateTime());
                    newTrade.getTransactions().add(lot);

                    trades.add(newTrade);
                }
            }
            else
            {
                long shares = position.stream().mapToLong(p -> p.getTransaction().getShares()).sum();

                Trade newTrade = new Trade(security, entry.getKey(), shares,
                                tradeDirection(position, shortCandidate, false));
                newTrade.setStart(position.get(0).getTransaction().getDateTime());
                newTrade.getTransactions().addAll(position);

                trades.add(newTrade);
            }
        }

        if (projected)
        {
            for (var trade : trades)
            {
                var closing = trade.getRealClosingTransaction().orElse(null);
                trade.setRealClosingTransaction(projection.viewLeg(closing));
                trade.calculate(client, converter, snapshotCache, transactions, closing);
            }
        }
        else
        {
            trades.forEach(t -> t.calculate(client, converter, snapshotCache));
        }

        return trades;
    }

    private List<TransactionPair<?>> projectedTransactions(Security security, WeightedPositionProjection projection)
    {
        List<TransactionPair<?>> pairs = new ArrayList<>();
        for (var portfolio : client.getPortfolios())
            for (var transaction : projection.transactions(portfolio))
                if (security.equals(transaction.getSecurity()))
                    pairs.add(new TransactionPair<>(portfolio, transaction));
        return pairs;
    }

    /**
     * Matches the given closing transaction against the open lots of the
     * portfolio and creates the resulting trades: one trade covering all
     * consumed lots ({@link TradeGrouping#COMBINED}) or one trade per consumed
     * lot ({@link TradeGrouping#PER_LOT}).
     */
    private List<Trade> createNewTrades(Map<Portfolio, List<TransactionPair<PortfolioTransaction>>> openTransactions,
                    TransactionPair<PortfolioTransaction> pair, boolean shortCandidate) throws TradeCollectorException
    {
        List<TransactionPair<PortfolioTransaction>> open = openTransactions.get(pair.getOwner());

        if (open == null || open.isEmpty())
            throw new TradeCollectorException(TradeCollectorException.Reason.NO_HOLDINGS_FOR_SELL,
                            MessageFormat.format(Messages.MsgErrorTradeCollector_NoHoldingsForSell,
                                            pair.getTransaction().getSecurity(), pair.getOwner(), pair));

        long sharesToDistribute = pair.getTransaction().getShares();

        // sort open to get fifo
        Collections.sort(open, BY_DATE_AND_TYPE);

        // the open lots consumed by this closing transaction. If a lot is
        // consumed only partially, the element is the split off part of it
        List<TransactionPair<PortfolioTransaction>> consumed = new ArrayList<>();

        for (TransactionPair<PortfolioTransaction> candidate : new ArrayList<>(open))
        {
            if (sharesToDistribute == 0)
                break;

            if (sharesToDistribute >= candidate.getTransaction().getShares())
            {
                consumed.add(candidate);
                open.remove(candidate);
                sharesToDistribute -= candidate.getTransaction().getShares();
            }
            else if (sharesToDistribute < candidate.getTransaction().getShares())
            {
                var owner = (Portfolio) pair.getOwner();
                var lotShares = candidate.getTransaction().getShares();

                var pieces = split(candidate, List.of(owner, owner),
                                new long[] { sharesToDistribute, lotShares - sharesToDistribute },
                                shortCandidate && opensShort(candidate));

                consumed.add(pieces.get(0));
                open.set(open.indexOf(candidate), pieces.get(1));

                sharesToDistribute = 0;
            }
        }

        // Transaction filters must refer to the original booking.
        TransactionPair<PortfolioTransaction> closing = pair;

        if (sharesToDistribute > 0)
        {
            long closedShares = pair.getTransaction().getShares() - sharesToDistribute;

            if (!shortCandidate || closedShares <= 0)
                throw new TradeCollectorException(TradeCollectorException.Reason.MISSING_HOLDINGS_FOR_SELL,
                                MessageFormat.format(Messages.MsgErrorTradeCollector_MissingHoldingsForSell,
                                                pair.getTransaction().getSecurity(), pair.getOwner(),
                                                Values.Share.format(sharesToDistribute), pair));

            var owner = (Portfolio) pair.getOwner();
            var pieces = split(pair, List.of(owner, owner), new long[] { closedShares, sharesToDistribute }, true);

            closing = pieces.get(0);
            open.add(pieces.get(1));
        }

        // if no lot has been consumed at all (a closing transaction without
        // shares), there is nothing to distribute and both groupings create the
        // same single trade
        var direction = tradeDirection(consumed, shortCandidate, sharesToDistribute > 0);
        if (grouping == TradeGrouping.PER_LOT && !consumed.isEmpty())
            return createTradePerLot(pair, closing, consumed, direction);
        else
            return List.of(createCombinedTrade(pair, closing, consumed, direction));
    }

    /**
     * Creates one trade holding all consumed lots and the closing transaction.
     */
    private Trade createCombinedTrade(TransactionPair<PortfolioTransaction> pair,
                    TransactionPair<PortfolioTransaction> closing, List<TransactionPair<PortfolioTransaction>> consumed,
                    Trade.Direction direction)
    {
        var newTrade = new Trade(pair.getTransaction().getSecurity(), (Portfolio) pair.getOwner(),
                        closing.getTransaction().getShares(), direction);

        if (!consumed.isEmpty())
            newTrade.setStart(consumed.get(0).getTransaction().getDateTime());

        newTrade.getTransactions().addAll(consumed);
        newTrade.getTransactions().add(closing);
        newTrade.setEnd(pair.getTransaction().getDateTime());
        newTrade.setRealClosingTransaction(pair.getTransaction());

        return newTrade;
    }

    /**
     * Creates one trade per consumed lot. Every trade holds its lot and its own
     * split copy of the closing transaction.
     */
    private List<Trade> createTradePerLot(TransactionPair<PortfolioTransaction> pair,
                    TransactionPair<PortfolioTransaction> closing, List<TransactionPair<PortfolioTransaction>> consumed,
                    Trade.Direction direction)
    {
        // Convert the closing amount only once when the direction is fixed.
        List<TransactionPair<PortfolioTransaction>> closingPieces = consumed.size() == 1 ? null
                        : split(closing, Collections.nCopies(consumed.size(), (Portfolio) pair.getOwner()),
                                        consumed.stream().mapToLong(lot -> lot.getTransaction().getShares()).toArray(),
                                        direction != Trade.Direction.INFERRED);

        var answer = new ArrayList<Trade>();

        for (int ii = 0; ii < consumed.size(); ii++)
        {
            TransactionPair<PortfolioTransaction> lot = consumed.get(ii);

            long lotShares = lot.getTransaction().getShares();
            var newTrade = new Trade(pair.getTransaction().getSecurity(), (Portfolio) pair.getOwner(), lotShares,
                            lotShares > 0 ? direction : Trade.Direction.INFERRED);
            newTrade.setStart(lot.getTransaction().getDateTime());
            newTrade.getTransactions().add(lot);

            newTrade.getTransactions().add(closingPieces == null ? closing : closingPieces.get(ii));

            newTrade.setEnd(pair.getTransaction().getDateTime());

            // the trade must keep the real closing transaction because the
            // ClientTransactionFilter identifies it by reference; a split copy
            // exists nowhere in the client and would be silently ignored
            newTrade.setRealClosingTransaction(pair.getTransaction());

            answer.add(newTrade);
        }

        return answer;
    }

    private static Optional<TransactionPair<PortfolioTransaction>> firstHolding(
                    List<TransactionPair<PortfolioTransaction>> lots)
    {
        return lots.stream().filter(lot -> lot.getTransaction().getShares() > 0).findFirst();
    }

    private static Trade.Direction tradeDirection(List<TransactionPair<PortfolioTransaction>> lots,
                    boolean shortCandidate, boolean crossesZero)
    {
        if (!shortCandidate)
            return Trade.Direction.INFERRED;

        var holding = firstHolding(lots);
        if (holding.isEmpty())
            return Trade.Direction.INFERRED;
        if (opensShort(holding.get()))
            return Trade.Direction.SHORT;

        // The purchase leg remains decisive across zero and after a zero-share liquidation.
        var first = lots.getFirst().getTransaction();
        boolean leadingZeroSale = first.getShares() == 0 && first.getType().isLiquidation();
        return crossesZero || leadingZeroSale ? Trade.Direction.LONG : Trade.Direction.INFERRED;
    }

    private static Trade.Direction tradeDirection(TransactionPair<PortfolioTransaction> lot)
    {
        return opensShort(lot) ? Trade.Direction.SHORT : Trade.Direction.INFERRED;
    }

    private static boolean opensShort(TransactionPair<PortfolioTransaction> lot)
    {
        return lot.getTransaction().getShares() > 0 && lot.getTransaction().getType().isLiquidation();
    }

    private void moveOpenTransaction(Map<Portfolio, List<TransactionPair<PortfolioTransaction>>> openTransactions,
                    TransactionPair<PortfolioTransaction> pair, List<Trade> trades, boolean shortCandidate)
                    throws TradeCollectorException
    {
        PortfolioTransferEntry transfer = (PortfolioTransferEntry) pair.getTransaction().getCrossEntry();
        Portfolio outbound = (Portfolio) transfer.getOwner(transfer.getSourceTransaction());
        Portfolio inbound = (Portfolio) transfer.getOwner(transfer.getTargetTransaction());

        // remove from outbound portfolio

        List<TransactionPair<PortfolioTransaction>> target = openTransactions.computeIfAbsent(inbound,
                        p -> new ArrayList<>());

        List<TransactionPair<PortfolioTransaction>> positions = openTransactions.computeIfAbsent(outbound,
                        p -> new ArrayList<>());

        boolean canDeliver = shortCandidate
                        ? firstHolding(positions).map(lot -> lot.getTransaction().getType().isPurchase()).orElse(false)
                        : !positions.isEmpty();
        boolean inboundHoldsShort = shortCandidate && target.stream().anyMatch(TradeCollector::opensShort);

        if (!canDeliver && !inboundHoldsShort)
            throw new TradeCollectorException(TradeCollectorException.Reason.NO_HOLDINGS_FOR_TRANSFER,
                            MessageFormat.format(Messages.MsgErrorTradeCollector_NoHoldingsForTransfer,
                                            pair.getTransaction().getSecurity(), outbound, inbound, pair));

        long sharesToTransfer = pair.getTransaction().getShares();

        // Match incoming long lots to open opposite lots first.
        if (canDeliver)
        {
            List<TransactionPair<PortfolioTransaction>> delivered = inboundHoldsShort ? new ArrayList<>() : target;
            sharesToTransfer = moveLots(positions, delivered, sharesToTransfer, inbound, outbound, inboundHoldsShort);
            if (inboundHoldsShort)
                coverWithDeliveredLots(openTransactions, pair, delivered, trades);
        }

        // Move the uncovered portion of an existing short lot to the source portfolio.
        if (sharesToTransfer > 0 && inboundHoldsShort)
            sharesToTransfer = moveLots(target, positions, sharesToTransfer, outbound, inbound, true);

        if (sharesToTransfer > 0)
        {
            throw new TradeCollectorException(TradeCollectorException.Reason.MISSING_HOLDINGS_FOR_TRANSFER,
                            MessageFormat.format(Messages.MsgErrorTradeCollector_MissingHoldingsForTransfer,
                                            pair.getTransaction().getSecurity(), outbound, inbound,
                                            Values.Share.format(sharesToTransfer), pair));
        }
    }

    private void coverWithDeliveredLots(Map<Portfolio, List<TransactionPair<PortfolioTransaction>>> openTransactions,
                    TransactionPair<PortfolioTransaction> transfer,
                    List<TransactionPair<PortfolioTransaction>> delivered, List<Trade> trades)
                    throws TradeCollectorException
    {
        var to = (Portfolio) transfer.getOwner();
        var open = openTransactions.get(to);
        long shortShares = open.stream().mapToLong(lot -> lot.getTransaction().getShares()).sum();

        for (var lot : delivered)
        {
            long shares = lot.getTransaction().getShares();
            if (shortShares == 0)
            {
                open.add(lot);
                continue;
            }

            var coveringLot = lot;
            if (shares > shortShares)
            {
                var pieces = split(lot, List.of(to, to), new long[] { shortShares, shares - shortShares }, true);
                coveringLot = pieces.get(0);
                lot = pieces.get(1);
            }

            var basis = coveringLot.getTransaction();
            if (basis.getShares() == 0)
                continue;

            // Transfers realize at historical cost and exchange rate.
            var net = AllocatedTradeTransaction.amountOf(coveringLot, converter);
            var gross = AllocatedTradeTransaction.grossOf(coveringLot, converter);
            var cover = createPortfolioTransactionPiece(to, basis, basis.getShares(), net.getAmount());
            cover.getTransaction().setDateTime(transfer.getTransaction().getDateTime());
            cover.getTransaction().setCurrencyCode(net.getCurrencyCode());
            cover.getTransaction().setNote(transfer.getTransaction().getNote());
            if (!net.equals(gross))
                cover.getTransaction().addUnit(new Unit(Unit.Type.FEE, net.subtract(gross)));

            var closed = createNewTrades(openTransactions, cover, true);
            closed.forEach(trade -> trade.setRealClosingTransaction(transfer.getTransaction()));
            trades.addAll(closed);
            shortShares -= basis.getShares();

            if (basis.getShares() < shares)
                open.add(lot);
        }
    }

    /**
     * Moves open FIFO lots, splitting the last lot if needed.
     *
     * @return shares without a matching lot
     */
    private long moveLots(List<TransactionPair<PortfolioTransaction>> from,
                    List<TransactionPair<PortfolioTransaction>> to, long sharesToTransfer, Portfolio toPortfolio,
                    Portfolio fromPortfolio, boolean preserveAmounts)
    {
        // sort positions to get fifo
        Collections.sort(from, BY_DATE_AND_TYPE);

        for (TransactionPair<PortfolioTransaction> candidate : new ArrayList<>(from))
        {
            if (sharesToTransfer == 0)
                break;

            if (sharesToTransfer >= candidate.getTransaction().getShares())
            {
                from.remove(candidate);
                to.add(candidate);
                sharesToTransfer -= candidate.getTransaction().getShares();
            }
            else if (sharesToTransfer < candidate.getTransaction().getShares())
            {
                long lotShares = candidate.getTransaction().getShares();

                var pieces = split(candidate, List.of(toPortfolio, fromPortfolio),
                                new long[] { sharesToTransfer, lotShares - sharesToTransfer }, preserveAmounts);

                to.add(pieces.get(0));
                from.set(from.indexOf(candidate), pieces.get(1));

                sharesToTransfer = 0;
            }
        }

        return sharesToTransfer;
    }

    /**
     * Splits a transaction by share weights. Shares are exact; amount, unit
     * amount and unit forex amount are apportioned so all pieces reconcile.
     *
     * @param newOwners
     *            one owner per piece; only copied {@link BuySellEntry}
     *            instances use it directly
     */
    private List<TransactionPair<PortfolioTransaction>> split(TransactionPair<PortfolioTransaction> candidate,
                    List<Portfolio> newOwners, long[] weights)
    {
        return split(candidate, newOwners, weights, false);
    }

    private List<TransactionPair<PortfolioTransaction>> split(TransactionPair<PortfolioTransaction> candidate,
                    List<Portfolio> newOwners, long[] weights, boolean preserveAmounts)
    {
        PortfolioTransaction t = candidate.getTransaction();

        if (newOwners.size() != weights.length)
            throw new IllegalArgumentException("one owner required per weight"); //$NON-NLS-1$

        if (LongStream.of(weights).sum() != t.getShares())
            throw new IllegalArgumentException(
                            MessageFormat.format("weights {0} do not add up to the {1} shares of {2}", //$NON-NLS-1$
                                            Arrays.toString(weights), t.getShares(), t));

        long[] amounts = Apportionment.distribute(t.getAmount(), weights);

        // Apportion each unit object independently; do not derive GROSS_VALUE
        // from amount, fees and taxes because imported transactions need not
        // reconcile.

        List<Unit> units = t.getUnits().toList();
        List<long[]> unitAmounts = new ArrayList<>();
        List<long[]> unitForexAmounts = new ArrayList<>();

        for (Unit unit : units)
        {
            unitAmounts.add(Apportionment.distribute(unit.getAmount().getAmount(), weights));
            unitForexAmounts.add(unit.getForex() != null
                            ? Apportionment.distribute(unit.getForex().getAmount(), weights)
                            : new long[weights.length]);
        }

        // Convert currency and determine gross amounts before splitting to avoid rounding fees twice.
        boolean allocateBasis = preserveAmounts || candidate instanceof AllocatedTradeTransaction;
        long[] netBasis = allocateBasis
                        ? Apportionment.distribute(AllocatedTradeTransaction.amountOf(candidate, converter).getAmount(),
                                        weights)
                        : null;
        long[] grossBasis = allocateBasis
                        ? Apportionment.distribute(AllocatedTradeTransaction.grossOf(candidate, converter).getAmount(),
                                        weights)
                        : null;

        long[] bookedGrossBasis = allocateBasis
                        ? Apportionment.distribute(AllocatedTradeTransaction.bookedGrossOf(candidate).getAmount(), weights)
                        : null;

        var answer = new ArrayList<TransactionPair<PortfolioTransaction>>();

        for (int ii = 0; ii < weights.length; ii++)
        {
            TransactionPair<PortfolioTransaction> piece;

            if (t.getCrossEntry() instanceof BuySellEntry entry)
                piece = createBuySellPiece(entry, newOwners.get(ii), weights[ii], amounts[ii]);
            else
                // a transaction without a cross entry is copied with the owner
                // of the candidate: it has no portfolio of its own to set, so
                // the new owner is deliberately ignored here
                piece = createPortfolioTransactionPiece((Portfolio) candidate.getOwner(), t, weights[ii], amounts[ii]);

            for (int jj = 0; jj < units.size(); jj++)
                piece.getTransaction()
                                .addUnit(units.get(jj).piece(unitAmounts.get(jj)[ii], unitForexAmounts.get(jj)[ii]));

            if (allocateBasis)
            {
                String currency = converter.getTermCurrency();
                piece = new AllocatedTradeTransaction(piece, Money.of(currency, netBasis[ii]),
                                Money.of(currency, grossBasis[ii]), Money.of(t.getCurrencyCode(), bookedGrossBasis[ii]));
            }

            answer.add(piece);
        }

        return answer;
    }

    private TransactionPair<PortfolioTransaction> createBuySellPiece(BuySellEntry entry, Portfolio portfolio,
                    long shares, long amount)
    {
        PortfolioTransaction t = entry.getPortfolioTransaction();

        BuySellEntry copy = new BuySellEntry();
        copy.setPortfolio(portfolio);
        copy.setAccount(entry.getAccount());

        copy.setDate(t.getDateTime());
        copy.setCurrencyCode(t.getCurrencyCode());
        copy.setSecurity(t.getSecurity());
        copy.setType(t.getType());
        copy.setNote(t.getNote());

        copy.setShares(shares);
        copy.setAmount(amount);

        return new TransactionPair<>(entry.getPortfolio(), copy.getPortfolioTransaction());
    }

    private TransactionPair<PortfolioTransaction> createPortfolioTransactionPiece(Portfolio portfolio,
                    PortfolioTransaction transaction, long shares, long amount)
    {
        PortfolioTransaction newTransaction = new PortfolioTransaction();
        newTransaction.setType(transaction.getType());
        newTransaction.setDateTime(transaction.getDateTime());
        newTransaction.setSecurity(transaction.getSecurity());
        newTransaction.setCurrencyCode(transaction.getCurrencyCode());
        newTransaction.setNote(transaction.getNote());

        newTransaction.setShares(shares);
        newTransaction.setAmount(amount);

        return new TransactionPair<>(portfolio, newTransaction);
    }

}
