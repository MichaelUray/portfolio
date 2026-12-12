package name.abuchen.portfolio.snapshot.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityEvent;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PerformanceIndex;
import name.abuchen.portfolio.snapshot.ShortCandidates;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.snapshot.filter.ReadOnlyPortfolio;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.snapshot.trades.Trade;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;
import name.abuchen.portfolio.snapshot.trades.TradeCollectorException;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class WeightedShortSnapshotTest
{
    private static final LocalDate DATE = LocalDate.of(2021, 1, 3);

    @Test
    public void equalWeightsUseTheSameJointQuoteInBothSnapshots()
    {
        checkTwoDepots(50, 50, -5, -700, -400);
    }

    @Test
    public void unequalWeightsUseTheSameJointQuoteInBothSnapshots()
    {
        checkTwoDepots(75, 25, -12.5, -1750, -600);
    }

    @Test
    public void selectingOnlyTheBuyingDepotUsesTheOfficialLongPercentage()
    {
        checkTwoDepots(0, 100, 10, 1400, 0);
    }

    @Test
    public void roundedCoversCloseTheProjectedShortAndRetainTheCash() throws TradeCollectorException
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var portfolio = new PortfolioBuilder(account).sell(security, "2021-01-01", 5, 502)
                        .buy(security, "2021-01-02", 2, 200).buy(security, "2021-01-03", 3, 300).addTo(client);
        int half = Classification.ONE_HUNDRED_PERCENT / 2;
        var filter = new PortfolioClientFilter(List.of(portfolio), List.of(account), Map.of(portfolio, half, account, half));
        var filtered = filter.filter(client);

        for (var grouping : TradeGrouping.values())
        {
            var trades = new TradeCollector(filtered, new TestCurrencyConverter(), grouping, new SnapshotCache())
                            .collect(security);
            assertEquals("Both rounded shares are covered in full", 2,
                            trades.stream().filter(Trade::isClosed).mapToLong(Trade::getShares).sum());
            assertTrue(trades.stream().allMatch(Trade::isClosed));
            assertTrue(trades.stream().noneMatch(Trade::isLong));
            assertEquals(1, trades.stream().mapToLong(trade -> trade.getProfitLoss().getAmount()).sum());
        }
    }

    @Test
    public void dailyValuationsUseTheSameProjectedSharesAsThePortfolio()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(1_000_000)).addTo(client);
        var portfolio = new PortfolioBuilder(account).sell(security, "2021-01-01", 5, 5)
                        .buy(security, "2021-01-02", 2, 2).buy(security, "2021-01-03", 3, 3).addTo(client);
        int half = Classification.ONE_HUNDRED_PERCENT / 2;
        var filter = new PortfolioClientFilter(List.of(portfolio), List.of(account), Map.of(portfolio, half, account, half));
        var filtered = filter.filter(client);
        var converter = new TestCurrencyConverter();
        var period = Interval.of(DATE.minusDays(3), DATE);
        var totals = PerformanceIndex.forClient(filtered, converter, period, new ArrayList<>()).getTotals();

        long[] values = { -2, -2, 0 };
        for (int day = 1; day <= values.length; day++)
        {
            var date = period.getStart().plusDays(day);
            var snapshot = ClientSnapshot.create(filtered, converter, date);
            long cash = snapshot.getAccounts().getFirst().getFunds().getAmount();
            assertEquals("Snapshot valuation on " + date, values[day - 1], snapshot.getMonetaryAssets().getAmount() - cash);
            assertEquals("Daily valuation on " + date, values[day - 1], totals[day] - cash);
        }
    }

    @Test
    public void nestedPortfolioWeightsPreserveTheOriginalShareQuantity()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(1_000_000)).addTo(client);
        var portfolio = new PortfolioBuilder(account).sell(security, "2021-01-01", 3, 40).addTo(client);
        int half = Classification.ONE_HUNDRED_PERCENT / 2;
        var halfFilter = new PortfolioClientFilter(List.of(portfolio), List.of(account), Map.of(portfolio, half, account, half));
        var halfClient = halfFilter.filter(client);
        var halfPortfolio = halfClient.getPortfolios().getFirst();
        var halfAccount = halfClient.getAccounts().getFirst();
        var secondHalf = new PortfolioClientFilter(List.of(halfPortfolio), List.of(halfAccount),
                        Map.of(halfPortfolio, half + half / 2, halfAccount, half + half / 2)).filter(halfClient);
        var converter = new TestCurrencyConverter();
        var period = Interval.of(DATE.minusDays(3), DATE.minusDays(2));

        var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(secondHalf, converter, period)
                        .getRecord(security).orElseThrow();
        assertEquals(-1L, record.getSharesHeld().longValue());
        assertEquals(-1L, record.getMarketValue().getAmount());
        assertEquals(14L, record.getDelta().getAmount());
    }

    @Test
    public void weightedTransferUsesTheIncomingLegForTheIncomingExcess()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var source = new PortfolioBuilder(account).sell(security, "2021-01-01", 5, 500)
                        .buy(security, "2021-01-02", 8, 800).addTo(client);
        var target = new PortfolioBuilder(account).addTo(client);
        var transfer = new PortfolioTransferEntry(source, target);
        transfer.setSecurity(security);
        transfer.setCurrencyCode("EUR");
        transfer.setDate(DATE.plusDays(1).atStartOfDay());
        transfer.setShares(2);
        transfer.setAmount(200);
        transfer.getTargetTransaction().setAmount(400);
        transfer.insert();
        int quarter = Classification.ONE_HUNDRED_PERCENT / 4;
        var filter = new PortfolioClientFilter(List.of(source, target), List.of(account),
                        Map.of(source, quarter, target, 3 * quarter));
        var view = filter.filter(client);
        var converter = new TestCurrencyConverter();
        var period = Interval.of(DATE.minusDays(3), DATE.plusDays(1));

        var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(view, converter, period).getRecord(security)
                        .orElseThrow();
        assertEquals(2L, record.getSharesHeld().longValue());
        assertEquals("Two share units valued at the incoming transfer fallback price", 400, record.getMarketValue().getAmount());
        assertEquals("Delta includes the incoming amount of the higher-weighted transfer leg", 125,
                record.getDelta().getAmount());
    }

    @Test
    public void laterShortDoesNotChangeTheEarlierAssetPositionOrTheDailyValuation()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(1_000_000)).addTo(client);
        var portfolio = new PortfolioBuilder(account).buy(security, "2021-01-01", 5, 500)
                        .buy(security, "2021-01-02", 1, 100).sell(security, "2021-01-04", 10, 1000).addTo(client);
        int half = Classification.ONE_HUNDRED_PERCENT / 2;
        var view = new PortfolioClientFilter(List.of(portfolio), List.of(account), Map.of(portfolio, half, account, half))
                        .filter(client);
        var converter = new TestCurrencyConverter();
        var start = LocalDate.of(2020, 12, 31);
        var lastDay = DATE.plusDays(1);
        var totals = PerformanceIndex.forClient(view, converter, Interval.of(start, lastDay), new ArrayList<>()).getTotals();

        checkDatedValuation(view, converter, security, start, DATE.minusDays(1), totals[2], 2, false);
        checkDatedValuation(view, converter, security, start, lastDay, totals[4], -2, true);
    }

    @Test
    public void ambiguousNegativeBalanceReturnsToOfficialValuationOnThatDay()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(1_000_000)).addTo(client);
        security.addEvent(new SecurityEvent(DATE.plusDays(2), SecurityEvent.Type.STOCK_SPLIT, "5:4"));
        security.addEvent(new SecurityEvent(DATE.plusDays(3), SecurityEvent.Type.STOCK_SPLIT, "4:5"));
        var shortDepot = new PortfolioBuilder(account).sell(security, "2021-01-01", 5, 500)
                        .buy(security, "2021-01-02", 5, 500).addTo(client);
        var splitDepot = new PortfolioBuilder(account).buy(security, "2021-01-01", 1, 100)
                        .buy(security, "2021-01-02", 2, 200).sell(security, "2021-01-04", 4, 400).addTo(client);
        var view = filter(client, shortDepot, splitDepot, 50, 50, 50);
        var converter = new TestCurrencyConverter();
        var start = LocalDate.of(2020, 12, 31);
        var ambiguous = DATE.plusDays(1);
        var totals = PerformanceIndex.forClient(view, converter, Interval.of(start, ambiguous), new ArrayList<>())
                        .getTotals();

        var history = ShortCandidates.history(security, security.getTransactions(client));
        assertEquals(ambiguous, history.firstAmbiguousNegative());
        checkDatedValuation(view, converter, security, start, DATE.minusDays(1), totals[2], 2, true);
        checkDatedValuation(view, converter, security, start, ambiguous, totals[4], -1, false);
    }

    @Test
    public void futureShortDoesNotChangeTheOfficialTransferBookingAtAnEarlierDate()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var source = new PortfolioBuilder(account).buy(security, "2021-01-02", 16, 1600)
                        .sell(security, "2021-01-05", 24, 2400).addTo(client);
        var target = new PortfolioBuilder(account).addTo(client);
        transfer(source, target, security);
        var half = filter(client, source, target, 50, 50, 50);
        var converter = new TestCurrencyConverter();
        var interval = Interval.of(DATE.minusDays(3), DATE);

        for (var view : List.of(filter(client, source, target, 25, 50, 50), filter(half, source, target, 50, 100, 100)))
        {
            var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(view, converter, interval)
                            .getRecord(security).orElseThrow();
            var position = ClientSnapshot.create(view, converter, DATE).getJointPortfolio().getPositionsBySecurity()
                            .get(security);
            assertEquals(6L, record.getSharesHeld().longValue());
            assertEquals(600L, record.getMarketValue().getAmount());
            assertEquals(600L, position.calculateValue().getAmount());
            assertEquals(0L, record.getDelta().getAmount());
            assertEquals(Double.valueOf(0), record.getDeltaPercent());
        }
    }

    private void checkDatedValuation(Client view, TestCurrencyConverter converter,
                    Security security, LocalDate start, LocalDate date, long total,
                    long shares, boolean candidate)
    {
        var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(view, converter, Interval.of(start, date))
                        .getRecord(security).orElseThrow();
        var snapshot = ClientSnapshot.create(view, converter, date);
        var position = snapshot.getJointPortfolio().getPositionsBySecurity().get(security);
        long cash = snapshot.getAccounts().getFirst().getFunds().getAmount();

        assertEquals("Shares in the securities view on " + date, shares, record.getSharesHeld().longValue());
        assertEquals("Value in the securities view on " + date, shares, record.getMarketValue().getAmount());
        assertEquals("Shares in the statement of assets on " + date, shares, position.getShares());
        assertEquals("Value in the statement of assets on " + date, shares, position.calculateValue().getAmount());
        assertEquals("Daily value on " + date, shares, total - cash);
        assertEquals(candidate, record.getDeltaPercent() == null);
    }

    @Test
    public void nestedTransfersUseTheSameIncomingBasisInBothWeightOrders()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var source = new PortfolioBuilder(account).sell(security, "2021-01-01", 8, 800)
                        .buy(security, "2021-01-02", 16, 1600).addTo(client);
        var target = new PortfolioBuilder(account).addTo(client);
        transfer(source, target, security);

        var converter = new TestCurrencyConverter();
        var interval = Interval.of(DATE.minusDays(3), DATE);
        for (var weighting : List.of(
                        new TransferWeights(50, 50, 50, 100, 4, 800, 200),
                        new TransferWeights(50, 100, 50, 50, 4, 800, 200),
                        new TransferWeights(50, 100, 50, 25, 2, 200, 0),
                        new TransferWeights(50, 25, 50, 100, 2, 200, 0),
                        new TransferWeights(100, 50, 25, 100, 4, 800, 200),
                        new TransferWeights(25, 100, 100, 50, 4, 800, 200),
                        new TransferWeights(50, 100, 50, 100, 8, 1600, 200)))
        {
            var direct = filter(client, source, target, weighting.firstSource() * weighting.secondSource() / 100,
                            weighting.firstTarget() * weighting.secondTarget() / 100, 50);
            var firstFilter = filter(client, source, target, weighting.firstSource(), weighting.firstTarget(), 50);
            var nested = filter(firstFilter, source, target, weighting.secondSource(), weighting.secondTarget(), 100);
            checkTransferView(direct, security, converter, interval, weighting);
            checkTransferView(nested, security, converter, interval, weighting);
        }
    }

    private record TransferWeights(int firstSource, int firstTarget, int secondSource, int secondTarget, long shares,
                    long value, long delta)
    {
    }

    private void checkTransferView(Client view, Security security, TestCurrencyConverter converter, Interval interval,
                    TransferWeights weighting)
    {
        var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(view, converter, interval)
                        .getRecord(security).orElseThrow();
        var position = ClientSnapshot.create(view, converter, DATE).getJointPortfolio().getPositionsBySecurity()
                        .get(security);
        assertEquals(weighting.shares(), record.getSharesHeld().longValue());
        assertEquals("Market value of shares bought via the transfer: " + weighting, weighting.value(),
                        record.getMarketValue().getAmount());
        assertEquals("Market value in the statement of assets: " + weighting, weighting.value(),
                        position.calculateValue().getAmount());
        assertEquals("Delta including the incoming amount: " + weighting, weighting.delta(), record.getDelta().getAmount());

        var projection = WeightedPositionProjection.forValuation(view, DATE);
        var legs = view.getPortfolios().stream().flatMap(portfolio -> projection.transactions(portfolio).stream())
                        .filter(booking -> booking.getDateTime().toLocalDate().equals(DATE)).toList();
        var outgoing = legs.stream().filter(booking -> booking.getType() == Type.TRANSFER_OUT).findFirst().orElseThrow();
        var incoming = legs.stream().filter(booking -> booking.getType() == Type.TRANSFER_IN).findFirst().orElseThrow();
        assertEquals(2L, outgoing.getShares());
        assertEquals(200L, outgoing.getAmount());
        assertEquals(2L, incoming.getShares());
        assertEquals(200L, incoming.getAmount());
        if (weighting.shares() == 2)
        {
            assertEquals("Equal weights leave no excess shares", 2, legs.size());
        }
        else
        {
            assertEquals("A higher incoming weight produces exactly one excess leg", 3, legs.size());
            var excess = legs.stream().filter(booking -> booking.getType() == Type.DELIVERY_INBOUND).findFirst()
                            .orElseThrow();
            assertEquals(weighting.shares() - 2, excess.getShares());
            assertEquals((weighting.shares() - 2) * 200, excess.getAmount());
        }
    }

    private void transfer(Portfolio source, Portfolio target, Security security)
    {
        var transfer = new PortfolioTransferEntry(source, target);
        transfer.setSecurity(security);
        transfer.setCurrencyCode("EUR");
        transfer.setDate(DATE.atStartOfDay());
        transfer.setShares(8);
        transfer.setAmount(800);
        transfer.getTargetTransaction().setAmount(1600);
        transfer.insert();
    }

    private Client filter(Client client, Portfolio source, Portfolio target, int sourceWeight, int targetWeight,
                    int accountWeight)
    {
        var from = client.getPortfolios().stream().filter(p -> ReadOnlyPortfolio.unwrap(p) == source).findFirst()
                        .orElseThrow();
        var to = client.getPortfolios().stream().filter(p -> ReadOnlyPortfolio.unwrap(p) == target).findFirst()
                        .orElseThrow();
        var account = client.getAccounts().getFirst();
        int scale = Classification.ONE_HUNDRED_PERCENT / 100;
        return new PortfolioClientFilter(List.of(from, to), List.of(account),
                        Map.of(from, sourceWeight * scale, to, targetWeight * scale, account, accountWeight * scale))
                                        .filter(client);
    }

    private void checkTwoDepots(int shortWeight, int longWeight, double shares, long value, long delta)
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var sold = new PortfolioBuilder(account).sellPrice(security, "2021-01-02", 20, 100).addTo(client);
        var bought = new PortfolioBuilder(account).buyPrice(security, "2021-01-03", 10, 140).addTo(client);
        int scale = Classification.ONE_HUNDRED_PERCENT / 100;
        var portfolios = shortWeight == 0 ? List.of(bought) : List.of(sold, bought);
        var filter = new PortfolioClientFilter(portfolios, List.of(account),
                        Map.of(sold, shortWeight * scale, bought, longWeight * scale));
        var filtered = filter.filter(client);
        var converter = new TestCurrencyConverter();
        var interval = Interval.of(DATE.minusDays(2), DATE);
        var record = LazySecurityPerformanceSnapshot.createForSecuritiesView(filtered, converter, interval).getRecord(security)
                        .orElseThrow();
        var position = ClientSnapshot.create(filtered, converter, DATE).getJointPortfolio().getPositionsBySecurity()
                        .get(security);

        assertEquals("Shares in the securities view", Values.Share.factorize(shares), record.getSharesHeld().longValue());
        assertEquals("Shares in the statement of assets", Values.Share.factorize(shares), position.getShares());
        assertEquals("Market value in the securities view", Values.Amount.factorize(value), record.getMarketValue().getAmount());
        assertEquals("Market value in the statement of assets", Values.Amount.factorize(value),
                position.calculateValue().getAmount());
        assertEquals("Delta in the securities view", Values.Amount.factorize(delta), record.getDelta().getAmount());
        if (shortWeight == 0)
            assertEquals("Delta percentage is retained for ordinary holdings", Double.valueOf(0), record.getDeltaPercent());
        else
            assertNull("Delta percentage is empty for the short-selling candidate", record.getDeltaPercent());
    }
}
