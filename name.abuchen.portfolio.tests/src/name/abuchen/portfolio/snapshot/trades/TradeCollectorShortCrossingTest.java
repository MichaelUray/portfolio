package name.abuchen.portfolio.snapshot.trades;

import static name.abuchen.portfolio.junit.PortfolioBuilder.amountOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.sharesOf;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityEvent;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ShortCandidates.LegacySplitBalance;
import name.abuchen.portfolio.snapshot.security.SnapshotCache;

@SuppressWarnings("nls")
public class TradeCollectorShortCrossingTest
{
    private static final String OPENING_DATE = "2026-11-02";
    private static final String CROSSING_DATE = "2026-11-03";
    private static final String VALUATION_DATE = "2026-11-04";
    private static final String CLOSING_DATE = "2026-11-05";

    @Test
    public void saleClosesLongAndOpensShort()
    {
        for (var grouping : TradeGrouping.values())
        {
            var client = new Client();
            var security = paper(client);
            new PortfolioBuilder().buy(security, OPENING_DATE, sharesOf(10), amountOf(1000))
                            .sell(security, CROSSING_DATE, sharesOf(15), amountOf(2250)).addTo(client);
            var trades = collectTrades(client, security, grouping);
            assertEquals(2, trades.size());
            var longTrade = trades.stream().filter(Trade::isClosed).findFirst().orElseThrow();
            var shortTrade = trades.stream().filter(trade -> !trade.isClosed()).findFirst().orElseThrow();
            assertTrade(longTrade, true, true, 10, 1000, 1500, 500);
            assertTrade(shortTrade, false, false, 5, 750, 650, 100);
            assertSame(client.getPortfolios().getFirst().getTransactions().getLast(),
                            longTrade.getRealClosingTransaction().orElseThrow());

            addClosing(client, security, Type.BUY, 600);
            trades = collectTrades(client, security, grouping);
            assertEquals(2, trades.size());
            assertTrade(trades.stream().filter(trade -> !trade.isLong()).findFirst().orElseThrow(), false, true, 5, 750,
                            600, 150);
            assertEquals(amountOf(650), trades.stream().filter(Trade::isClosed)
                            .mapToLong(trade -> trade.getProfitLoss().getAmount()).sum());
        }
    }

    @Test
    public void purchaseClosesShortAndOpensLong()
    {
        for (var grouping : TradeGrouping.values())
        {
            var client = new Client();
            var security = paper(client);
            new PortfolioBuilder().sell(security, OPENING_DATE, sharesOf(10), amountOf(1000))
                            .buy(security, CROSSING_DATE, sharesOf(15), amountOf(1200)).addTo(client);
            var trades = collectTrades(client, security, grouping);
            assertEquals(2, trades.size());
            var shortTrade = trades.stream().filter(Trade::isClosed).findFirst().orElseThrow();
            var longTrade = trades.stream().filter(trade -> !trade.isClosed()).findFirst().orElseThrow();
            assertTrade(shortTrade, false, true, 10, 1000, 800, 200);
            assertTrade(longTrade, true, false, 5, 400, 650, 250);
            assertSame(client.getPortfolios().getFirst().getTransactions().getLast(),
                            shortTrade.getRealClosingTransaction().orElseThrow());

            addClosing(client, security, Type.SELL, 450);
            trades = collectTrades(client, security, grouping);
            assertEquals(2, trades.size());
            assertTrade(trades.stream().filter(Trade::isLong).findFirst().orElseThrow(), true, true, 5, 400, 450, 50);
            assertEquals(amountOf(250), trades.stream().filter(Trade::isClosed)
                            .mapToLong(trade -> trade.getProfitLoss().getAmount()).sum());
        }
    }

    @Test
    public void crossingAllocatesNetAndGrossIndependentlyInCombinedTrade()
    {
        assertCentAllocation(TradeGrouping.COMBINED, List.of(199L), List.of(-1L));
    }

    @Test
    public void crossingAllocatesNetAndGrossIndependentlyPerLot()
    {
        assertCentAllocation(TradeGrouping.PER_LOT, List.of(100L, 99L), List.of(0L, -1L));
    }

    private static void assertCentAllocation(TradeGrouping grouping, List<Long> closingLegs, List<Long> grossGains)
    {
        var client = new Client();
        var security = paper(client);
        new PortfolioBuilder().buy(security, "2026-10-30", sharesOf(1), 100)
                        .buy(security, OPENING_DATE, sharesOf(1), 100)
                        .sell(security, CROSSING_DATE, sharesOf(3), 298, 1, 0).addTo(client);

        var trades = collectTrades(client, security, grouping);
        var open = trades.stream().filter(trade -> !trade.isClosed()).toList();
        var closed = trades.stream().filter(Trade::isClosed).toList();
        assertEquals(1, open.size());
        assertFalse(open.getFirst().isLong());
        assertEquals(sharesOf(1), open.getFirst().getShares());
        assertEquals(99, open.getFirst().getEntryValue().getAmount());
        assertEquals(closingLegs, closed.stream().map(trade -> trade.getExitValue().getAmount()).toList());

        var expected = new GrossAmounts(closingLegs, 100, grossGains);
        var actual = new GrossAmounts(
                        closed.stream().map(trade -> trade.getExitValueWithoutTaxesAndFees().getAmount()).toList(),
                        open.getFirst().getEntryValueWithoutTaxesAndFees().getAmount(),
                        closed.stream().map(trade -> trade.getProfitLossWithoutTaxesAndFees().getAmount()).toList());
        assertEquals(grouping.name(), expected, actual);
    }

    @Test
    public void sameTimePartialCoverRemainsClosingLeg() throws TradeCollectorException
    {
        var client = new Client();
        var security = paper(client);
        new PortfolioBuilder().sell(security, "2020-02-07T09:00", sharesOf(2), 20_000)
                        .buy(security, "2020-02-07T09:00", sharesOf(1), 8000)
                        .buy(security, "2020-02-08", sharesOf(1), 7500)
                        .buy(security, "2020-02-09", sharesOf(1), 9000)
                        .sell(security, "2020-02-10", sharesOf(1), 10_000).addTo(client);

        for (var grouping : TradeGrouping.values())
        {
            var trades = collector(client, grouping).collect(security);
            assertEquals(3, trades.size());
            assertTrade(trades.get(0), false, true, 1, 100, 80, 20);
            assertTrade(trades.get(1), false, true, 1, 100, 75, 25);
            for (var trade : trades.subList(0, 2))
            {
                assertEquals(Type.BUY, trade.getClosingTransaction().orElseThrow().getTransaction().getType());
                assertEquals(Type.BUY, trade.getRealClosingTransaction().orElseThrow().getType());
            }
            assertTrade(trades.getLast(), true, true, 1, 90, 100, 10);
        }
    }

    @Test
    public void timedBuyKeepsItsFifoPlaceAheadOfUntimedBuy() throws TradeCollectorException
    {
        var client = new Client();
        var security = paper(client);
        new PortfolioBuilder().buy(security, "2020-02-07T12:00", sharesOf(1), 10_000)
                        .buy(security, "2020-02-07", sharesOf(1), 20_000)
                        .sell(security, "2020-02-09", sharesOf(1), 15_000).addTo(client);

        for (var grouping : TradeGrouping.values())
            assertTrade(collector(client, grouping).collect(security).getFirst(), true, true, 1, 100, 150, 50);
    }

    @Test
    public void timedBuyThenUntimedSaleKeepsOfficialDirection() throws TradeCollectorException
    {
        var client = new Client();
        var security = paper(client);
        new PortfolioBuilder().buy(security, "2020-02-07T12:00", sharesOf(1), 10_000)
                        .sell(security, "2020-02-07", sharesOf(1), 20_000).addTo(client);
        var otherSecurity = paper(client);
        new PortfolioBuilder().sell(otherSecurity, "2020-02-08", sharesOf(1), 10_000).addTo(client);

        for (var grouping : TradeGrouping.values())
        {
            var collector = collector(client, grouping);
            assertFalse(collector.collect(otherSecurity).getFirst().isLong());
            var trade = collector.collect(security).getFirst();
            assertTrade(trade, false, true, 1, 100, 200, -100);
            assertEquals(Type.SELL, trade.getRealClosingTransaction().orElseThrow().getType());
            assertEquals(Type.BUY, trade.getLastTransaction().getTransaction().getType());
        }
    }

    @Test
    public void equalRankedPurchasesKeepOfficialTotals() throws TradeCollectorException
    {
        for (var buyDate : List.of("2020-01-08", "2020-01-08T12:00"))
        {
            var client = new Client();
            var security = paper(client);
            var portfolio = new PortfolioBuilder().buy(security, buyDate, sharesOf(1), 10_000)
                            .buy(security, buyDate, sharesOf(1), 10_000).buy(security, buyDate, sharesOf(1), 10_000)
                            .sell(security, "2020-01-10", sharesOf(1), 15_000)
                            .sell(security, "2020-01-13", sharesOf(2), 14_000).addTo(client);
            var notes = List.of("first", "second", "third", "partial sale", "final sale");
            for (int i = 0; i < notes.size(); i++)
                portfolio.getTransactions().get(i).setNote(notes.get(i));

            var combined = collector(client, TradeGrouping.COMBINED).collect(security);
            assertEquals(2, combined.size());
            assertEquals(List.of("first", "partial sale"), notes(combined.getFirst()));
            assertTrue(Set.of(List.of("second", "third", "final sale"), List.of("third", "second", "final sale"))
                            .contains(notes(combined.getLast())));
            var perLot = collector(client, TradeGrouping.PER_LOT).collect(security);
            assertEquals(3, perLot.size());
            assertEquals(Set.of(List.of("first", "partial sale"), List.of("second", "final sale"),
                            List.of("third", "final sale")),
                            Set.copyOf(perLot.stream().map(TradeCollectorShortCrossingTest::notes).toList()));
            for (var trades : List.of(combined, perLot))
            {
                assertEquals(sharesOf(3), trades.stream().mapToLong(Trade::getShares).sum());
                assertEquals(30_000, trades.stream().mapToLong(t -> t.getEntryValue().getAmount()).sum());
                assertEquals(29_000, trades.stream().mapToLong(t -> t.getExitValue().getAmount()).sum());
                assertEquals(-1000, trades.stream().mapToLong(t -> t.getProfitLoss().getAmount()).sum());
            }
        }
    }

    @Test
    public void intradayNegativeBalanceKeepsOfficialError()
    {
        var client = new Client();
        var security = paper(client);
        new PortfolioBuilder().buy(security, OPENING_DATE, sharesOf(1), 10_000)
                        .sell(security, CROSSING_DATE + "T10:00", sharesOf(2), 20_000)
                        .buy(security, CROSSING_DATE + "T12:00", sharesOf(1), 10_000).addTo(client);

        for (var grouping : TradeGrouping.values())
            assertOfficialError(collector(client, grouping), security);
    }

    @Test
    public void ambiguousSplitBalancesKeepOfficialError()
    {
        assertSplitError(2, 5, "5:4", "4:5");
        assertSplitError(1, 4, "4:3", "4:3");
        assertSplitError(100_000_000, 200_000_002, "1:2", "2:1");
    }

    private record GrossAmounts(List<Long> closingProceeds, long openingProceeds, List<Long> closedGains)
    {
    }

    private static void assertSplitError(long buyShares, long saleShares, String firstRatio, String secondRatio)
    {
        var client = new Client();
        var security = paper(client);
        var portfolio = new PortfolioBuilder().buy(security, "2020-01-02", buyShares, 100)
                        .buy(security, "2020-01-03", buyShares, 100)
                        .sell(security, "2020-01-04", saleShares, 200).addTo(client);
        security.addEvent(new SecurityEvent(LocalDate.parse("2020-01-05"), SecurityEvent.Type.STOCK_SPLIT, firstRatio));
        security.addEvent(new SecurityEvent(LocalDate.parse("2020-01-06"), SecurityEvent.Type.STOCK_SPLIT, secondRatio));

        var expectedWarning = new LegacySplitBalance(portfolio, LocalDate.parse("2020-01-04"),
                        LocalDate.parse("2020-01-06"), BigInteger.valueOf(2 * buyShares - saleShares));
        for (var grouping : TradeGrouping.values())
        {
            var collector = collector(client, grouping);
            assertOfficialError(collector, security);
            assertEquals(expectedWarning, collector.getPossibleLegacySplitRounding(security).orElseThrow());
        }
    }

    private static void addClosing(Client client, Security security, Type type, int amount)
    {
        client.getPortfolios().getFirst().addTransaction(new PortfolioTransaction(
                        LocalDateTime.parse(CLOSING_DATE + "T00:00"), CurrencyUnit.EUR, amountOf(amount), security,
                        sharesOf(5), type, 0, 0));
    }

    private static List<Trade> collectTrades(Client client, Security security, TradeGrouping grouping)
    {
        try
        {
            return collector(client, grouping).collect(security);
        }
        catch (TradeCollectorException e)
        {
            throw new AssertionError(grouping + ": " + e.getReason(), e);
        }
    }

    private static void assertOfficialError(TradeCollector collector, Security security)
    {
        var error = assertThrows(TradeCollectorException.class, () -> collector.collect(security));
        assertEquals(TradeCollectorException.Reason.MISSING_HOLDINGS_FOR_SELL, error.getReason());
    }

    private static Security paper(Client client)
    {
        return new SecurityBuilder().addPrice("2020-02-07", Values.Quote.factorize(100))
                        .addPrice(VALUATION_DATE, Values.Quote.factorize(130)).addTo(client);
    }

    private static TradeCollector collector(Client client, TradeGrouping grouping)
    {
        return new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache());
    }

    private static List<String> notes(Trade trade)
    {
        return trade.getTransactions().stream().map(TransactionPair::getTransaction).map(tx -> tx.getNote()).toList();
    }

    private static void assertTrade(Trade trade, boolean isLong, boolean closed, int shares, double entry,
                    double exit, double profit)
    {
        assertEquals(isLong, trade.isLong());
        assertEquals(closed, trade.isClosed());
        assertEquals(sharesOf(shares), trade.getShares());
        assertEquals(amountOf(entry), trade.getEntryValue().getAmount());
        assertEquals(amountOf(exit), trade.getExitValue().getAmount());
        assertEquals(amountOf(profit), trade.getProfitLoss().getAmount());
    }
}
