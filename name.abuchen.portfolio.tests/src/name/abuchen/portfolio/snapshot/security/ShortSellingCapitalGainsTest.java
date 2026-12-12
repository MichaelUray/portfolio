package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.number.IsCloseTo.closeTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.snapshot.trades.Trade;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;
import name.abuchen.portfolio.snapshot.trades.TradeCollectorException;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class ShortSellingCapitalGainsTest
{
    private static final Interval YEAR_2020 = Interval.of(LocalDate.parse("2019-12-31"), LocalDate.parse("2020-12-31"));

    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static long shares(double shares)
    {
        return Values.Share.factorize(shares);
    }

    private static long amount(double amount)
    {
        return Values.Amount.factorize(amount);
    }

    private static LazySecurityPerformanceRecord record(Client client, Security security, Interval interval)
    {
        return LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval).getRecord(security)
                        .orElseThrow(IllegalArgumentException::new);
    }

    private static void assertRealized(LazySecurityPerformanceRecord record, CostMethod method,
                    TaxesAndFees taxesAndFees, Money expected)
    {
        CapitalGainsRecord realized = record.getRealizedCapitalGains(method, taxesAndFees);
        assertThat(method + " " + taxesAndFees, realized.getCapitalGains(), is(expected));

        if (method == CostMethod.FIFO && !expected.isZero())
            assertThat("trail " + taxesAndFees, realized.getCapitalGainsTrail().getValue(), is(expected));
    }

    private static void assertRealized(LazySecurityPerformanceRecord record, Money expected)
    {
        for (CostMethod method : CostMethod.values())
            for (TaxesAndFees taxesAndFees : TaxesAndFees.values())
                assertRealized(record, method, taxesAndFees, expected);
    }

    private static void assertCost(LazySecurityPerformanceRecord record, Money expected)
    {
        for (CostMethod method : CostMethod.values())
            for (TaxesAndFees taxesAndFees : TaxesAndFees.values())
                assertThat(method + " " + taxesAndFees, record.getCost(method, taxesAndFees), is(expected));
    }

    private static void assertUnrealized(LazySecurityPerformanceRecord record, CostMethod method, Money expected)
    {
        CapitalGainsRecord unrealized = record.getUnrealizedCapitalGains(method);
        assertThat(method.toString(), unrealized.getCapitalGains(), is(expected));

        if (method == CostMethod.FIFO && !expected.isZero())
            assertThat("trail", unrealized.getCapitalGainsTrail().getValue(), is(expected));
    }

    @Test
    public void testShortSaleWithGain()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(5000)) //
                        .buy(security, "2020-06-02", shares(100), amount(4000)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        assertRealized(record, eur(1000));
        assertCost(record, eur(0));
        assertThat(record.getSharesHeld(), is(0L));
        assertUnrealized(record, CostMethod.FIFO, eur(0));
        assertUnrealized(record, CostMethod.MOVING_AVERAGE, eur(0));
        assertThat(record.getFees(), is(eur(0)));
    }

    @Test
    public void testShortSaleWithLossAndFees()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(4990), amount(10)) //
                        .buy(security, "2020-06-02", shares(100), amount(6010), amount(10), 0) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        for (CostMethod method : CostMethod.values())
        {
            assertRealized(record, method, TaxesAndFees.NOT_INCLUDED, eur(-1000));
            assertRealized(record, method, TaxesAndFees.INCLUDED, eur(-1020));
        }

        assertCost(record, eur(0));
        assertThat(record.getFees(), is(eur(20)));
    }

    @Test
    public void testPartialCoverWithRemainingShortPosition()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(45)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(5000)) //
                        .buy(security, "2020-04-01", shares(40), amount(1600)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        assertRealized(record, eur(400));
        assertThat(record.getSharesHeld(), is(shares(-60)));
        assertCost(record, eur(-3000));
        assertThat(record.getMarketValue(), is(eur(-2700)));

        for (CostMethod method : CostMethod.values())
        {
            assertUnrealized(record, method, eur(300));
            assertThat(record.getCostPerSharesHeld(method, TaxesAndFees.INCLUDED),
                            is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(50))));
            assertThat(record.getCapitalGainsOnHoldings(method), is(eur(300)));
            assertThat(record.getCapitalGainsOnHoldingsPercent(method), closeTo(0.1, 1e-10));
        }
    }

    @Test
    public void testFifoVersusMovingAverageWithTwoShortLots()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(52)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(5000)) //
                        .sell(security, "2020-03-10", shares(100), amount(6000)) //
                        .buy(security, "2020-04-01", shares(100), amount(5200)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        for (TaxesAndFees taxesAndFees : TaxesAndFees.values())
        {
            assertRealized(record, CostMethod.FIFO, taxesAndFees, eur(-200));
            assertRealized(record, CostMethod.MOVING_AVERAGE, taxesAndFees, eur(300));
            assertThat(record.getCost(CostMethod.FIFO, taxesAndFees), is(eur(-6000)));
            assertThat(record.getCost(CostMethod.MOVING_AVERAGE, taxesAndFees), is(eur(-5500)));
        }

        assertUnrealized(record, CostMethod.FIFO, eur(800));
        assertUnrealized(record, CostMethod.MOVING_AVERAGE, eur(300));
    }

    @Test
    public void testLongToShortInOneTransaction() throws TradeCollectorException
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .buy(security, "2020-02-03", shares(100), amount(4000)) //
                        .sell(security, "2020-03-02", shares(150), amount(7500)) //
                        .buy(security, "2020-04-01", shares(50), amount(2250)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);
        assertRealized(record, eur(1250));
        assertClosedTradeSums(client, security, record, 125_000, 125_000);
        assertCost(record, eur(0));
        assertThat(record.getSharesHeld(), is(0L));

        var interim = record(client, security,
                        Interval.of(LocalDate.parse("2019-12-31"), LocalDate.parse("2020-03-31")));
        assertRealized(interim, eur(1000));
        assertThat(interim.getSharesHeld(), is(shares(-50)));
        assertCost(interim, eur(-2500));
    }

    @Test
    public void testLongToShortInOneTransactionWithFees()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .buy(security, "2020-02-03", shares(100), amount(4000)) //
                        .sell(security, "2020-03-02", shares(150), amount(7485), amount(15)) //
                        .addTo(client);

        var interim = record(client, security,
                        Interval.of(LocalDate.parse("2019-12-31"), LocalDate.parse("2020-03-31")));

        for (CostMethod method : CostMethod.values())
        {
            assertRealized(interim, method, TaxesAndFees.INCLUDED, eur(990));
            assertRealized(interim, method, TaxesAndFees.NOT_INCLUDED, eur(1000));
            assertThat(interim.getCost(method, TaxesAndFees.INCLUDED), is(eur(-2495)));
            assertThat(interim.getCost(method, TaxesAndFees.NOT_INCLUDED), is(eur(-2500)));
        }
    }

    @Test
    public void testShortToLongInOneTransaction() throws TradeCollectorException
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(45)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(5000)) //
                        .buy(security, "2020-04-01", shares(150), amount(6000)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        assertRealized(record, eur(1000));
        assertClosedTradeSums(client, security, record, 100_000, 100_000);
        assertThat(record.getSharesHeld(), is(shares(50)));
        assertCost(record, eur(2000));
        assertUnrealized(record, CostMethod.FIFO, eur(250));
        assertUnrealized(record, CostMethod.MOVING_AVERAGE, eur(250));
    }

    @Test
    public void testIntradayShortWithTime()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2020-03-02T10:00", shares(100), amount(5000)) //
                        .buy(security, "2020-03-02T15:00", shares(100), amount(4900)) //
                        .addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2019-12-01", shares(1), amount(50)) //
                        .buy(security, "2019-12-02", shares(1), amount(50)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);
        assertRealized(record, eur(100));
        assertCost(record, eur(0));
    }

    @Test
    public void testIntradayRoundTripWithoutTime()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        // Without times, the same-day purchase takes precedence.
        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(100), amount(5000)) //
                        .buy(security, "2020-03-02", shares(100), amount(4900)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);
        assertRealized(record, eur(100));
        assertCost(record, eur(0));
    }

    @Test
    public void testShortSaleInForex()
    {
        Client client = new Client();
        Security security = new SecurityBuilder(CurrencyUnit.USD).addTo(client);
        Account account = new AccountBuilder().addTo(client);
        Portfolio portfolio = new PortfolioBuilder(account).addTo(client);

        addForexEntry(portfolio, account, security, PortfolioTransaction.Type.SELL, "2015-01-05", 10, 900, 1000, "0.9");
        addForexEntry(portfolio, account, security, PortfolioTransaction.Type.BUY, "2015-01-09", 10, 800, 800, "1.0");

        var record = record(client, security,
                        Interval.of(LocalDate.parse("2014-12-31"), LocalDate.parse("2015-01-16")));

        for (CostMethod method : CostMethod.values())
        {
            for (TaxesAndFees taxesAndFees : TaxesAndFees.values())
            {
                CapitalGainsRecord realized = record.getRealizedCapitalGains(method, taxesAndFees);
                assertThat(realized.getCapitalGains(), is(eur(100)));
                assertThat(realized.getForexCaptialGains(), is(eur(-100)));

                if (method == CostMethod.FIFO)
                {
                    assertThat(realized.getCapitalGainsTrail().getValue(), is(eur(100)));
                    assertThat(realized.getForexCapitalGainsTrail().getValue(), is(eur(-100)));
                }
            }
        }

        assertCost(record, eur(0));
    }

    private static void addForexEntry(Portfolio portfolio, Account account, Security security,
                    PortfolioTransaction.Type type, String date, double shares, double amountEUR, double amountUSD,
                    String rate)
    {
        Money amount = eur(amountEUR);
        BuySellEntry entry = new BuySellEntry(portfolio, account);
        entry.setType(type);
        entry.setSecurity(security);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setShares(shares(shares));
        entry.setMonetaryAmount(amount);
        entry.getPortfolioTransaction().addUnit(new Unit(Unit.Type.GROSS_VALUE, amount,
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(amountUSD)), new BigDecimal(rate)));
        entry.insert();
    }

    @Test
    public void testShortSaleAcrossStockSplit()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        // The 4:1 split adjusts the earlier sale's shares and preserves its proceeds.
        new PortfolioBuilder() //
                        .sell(security, "2020-03-02", shares(40), amount(4000)) //
                        .buy(security, "2020-09-01", shares(40), amount(3600)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);
        assertRealized(record, eur(400));
        assertThat(record.getSharesHeld(), is(0L));
        assertCost(record, eur(0));
    }

    @Test
    public void testReportingPeriodStartsWithOpenShortPosition()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2019-12-31", Values.Quote.factorize(55)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2019-06-03", shares(100), amount(5000)) //
                        .buy(security, "2020-03-02", shares(100), amount(5200)) //
                        .addTo(client);

        var year2020 = record(client, security, YEAR_2020);
        assertRealized(year2020, eur(300));
        assertCost(year2020, eur(0));

        var year2019 = record(client, security,
                        Interval.of(LocalDate.parse("2018-12-31"), LocalDate.parse("2019-12-31")));
        assertRealized(year2019, eur(0));
        assertCost(year2019, eur(-5000));
        assertUnrealized(year2019, CostMethod.FIFO, eur(-500));
        assertUnrealized(year2019, CostMethod.MOVING_AVERAGE, eur(-500));

        var all = record(client, security, Interval.of(LocalDate.parse("2018-12-31"), LocalDate.parse("2020-12-31")));
        assertRealized(all, eur(-200));
        assertCost(all, eur(0));
    }

    @Test
    public void testLongPositionIsUnchanged()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder() //
                        .buy(security, "2020-02-03", shares(100), amount(4000)) //
                        .sell(security, "2020-03-02", shares(40), amount(2000)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);
        assertRealized(record, eur(400));
        assertCost(record, eur(2400));
        assertThat(record.getSharesHeld(), is(shares(60)));
    }

    @Test
    public void testLongAndShortInTwoPortfolios()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder(new Account("A")) //
                        .buy(security, "2020-02-03", shares(100), amount(4000)) //
                        .addTo(client);
        new PortfolioBuilder(new Account("B")) //
                        .sell(security, "2020-03-02", shares(50), amount(2500)) //
                        .addTo(client);

        var record = record(client, security, YEAR_2020);

        assertThat(record.getSharesHeld(), is(shares(50)));

        // Opposite FIFO lots in separate portfolios can remain open.
        assertRealized(record, CostMethod.FIFO, TaxesAndFees.INCLUDED, eur(0));
        assertThat(record.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(1500)));

        // the moving average pools all portfolios
        assertRealized(record, CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED, eur(500));
        assertThat(record.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED), is(eur(2000)));
    }

    @Test
    public void testDeltaPercentIsBlankOnlyForShortCandidateInMixedView()
    {
        var client = new Client();
        var shortSecurity = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(9)).addTo(client);
        var longSecurity = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(12)).addTo(client);
        new PortfolioBuilder().sell(shortSecurity, "2020-03-01", shares(1), 1000)
                        .buy(longSecurity, "2020-03-02", shares(1), 1000).addTo(client);

        var snapshot = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), YEAR_2020);
        var shortRecord = snapshot.getRecord(shortSecurity).orElseThrow();
        var longRecord = snapshot.getRecord(longSecurity).orElseThrow();
        assertThat(shortRecord.getDelta(), is(eur(1)));
        assertNull(shortRecord.getDeltaPercent());
        assertThat(longRecord.getDeltaPercent(), is(0.2));
    }

    @Test
    public void testWeightRoundingDoesNotTurnANonCandidateIntoAShort()
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        var control = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(9)).addTo(client);
        var longDepot = new PortfolioBuilder(account).buy(security, "2020-03-01", 1, 53)
                        .buy(security, "2020-03-01", 1, 69).sell(security, "2020-03-02", 2, 95).addTo(client);
        var shortDepot = new PortfolioBuilder().sell(control, "2020-03-01", shares(1), 1000).addTo(client);
        var weighted = new PortfolioClientFilter(List.of(longDepot, shortDepot), List.of(account), Map.of(longDepot, 5000))
                        .filter(client);

        var result = record(weighted, security, YEAR_2020);
        assertEquals(-1, result.getSharesHeld().longValue());
        assertThat(result.getDelta(), is(eur(-0.12)));
        assertThat(result.getDeltaPercent(), is(-0.2));
    }

    @Test
    public void testFullyCoveredShortKeepsTheWholePurchaseAmount()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sell(security, "2020-03-01", shares(1), 10000)
                        .sell(security, "2020-03-02", shares(1), 10000).sell(security, "2020-03-03", shares(1), 10000)
                        .buy(security, "2020-04-01", shares(3), 29999, 1, 1).addTo(client);

        var r = record(client, security, YEAR_2020);
        for (var method : CostMethod.values())
        {
            assertEquals(1, r.getRealizedCapitalGains(method, TaxesAndFees.INCLUDED).getCapitalGains().getAmount());
            assertEquals(3, r.getRealizedCapitalGains(method, TaxesAndFees.NOT_INCLUDED).getCapitalGains().getAmount());
        }
        assertEquals(1, r.getRealizedCapitalGains(CostMethod.FIFO, TaxesAndFees.INCLUDED).getCapitalGainsTrail()
                        .getValue().getAmount());
    }

    @Test
    public void testFifoRoundsTheWholeClosingPartBeforeOpeningShort() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-04-02", Values.Quote.factorize(1)).addTo(client);
        new PortfolioBuilder().buy(security, "2020-03-01", shares(1), 100).buy(security, "2020-03-02", shares(1), 100)
                        .sell(security, "2020-04-01", shares(3), 298, 1, 0).addTo(client);

        var r = record(client, security, Interval.of(YEAR_2020.getStart(), LocalDate.parse("2020-04-02")));
        assertEquals(-99, r.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED).getAmount());
        assertEquals(-1, r.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount());
        assertEquals(-100, r.getCost(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED).getAmount());
        assertEquals(0, r.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount());
        assertClosedTradeSums(client, security, r, -1, -1);
    }

    private static void assertClosedTradeSums(Client client, Security security, LazySecurityPerformanceRecord record,
                    long gross, long net) throws TradeCollectorException
    {
        var fifoGross = record.getRealizedCapitalGains(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED).getCapitalGains();
        var fifoNet = record.getRealizedCapitalGains(CostMethod.FIFO, TaxesAndFees.INCLUDED).getCapitalGains();
        assertEquals(gross, fifoGross.getAmount());
        assertEquals(net, fifoNet.getAmount());
        for (var grouping : TradeGrouping.values())
        {
            var trades = new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache())
                            .collect(security).stream().filter(Trade::isClosed).toList();
            assertEquals(grouping.name(), gross,
                            trades.stream().mapToLong(t -> t.getProfitLossWithoutTaxesAndFees().getAmount()).sum());
            assertEquals(grouping.name(), net, trades.stream().mapToLong(t -> t.getProfitLoss().getAmount()).sum());
        }
    }

    @Test
    public void testFifoHalfCentOfShortLotGoesToFirstCover() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        var depot = new PortfolioBuilder().sell(security, "2020-03-01", shares(2), 201)
                        .buy(security, "2020-04-01", shares(1), 90).addTo(client);

        var interim = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, interim, 11, 11);
        assertThat(interim.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-1)));
        assertUnrealized(interim, CostMethod.FIFO, eur(0));

        addCover(depot, security, "2020-05-01");
        var closed = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, closed, 21, 21);
        assertCost(closed, eur(0));
    }

    @Test
    public void testFifoShortLotAllocatesRemainingAmountAtEachCover() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        var depot = new PortfolioBuilder().sell(security, "2020-03-01", shares(3), 301)
                        .buy(security, "2020-04-01", shares(1), 90).addTo(client);

        var afterFirst = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, afterFirst, 10, 10);
        assertThat(afterFirst.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-2.01)));

        addCover(depot, security, "2020-05-01");

        var afterSecond = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, afterSecond, 21, 21);
        assertThat(afterSecond.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-1)));
        assertUnrealized(afterSecond, CostMethod.FIFO, eur(0));
    }

    @Test
    public void testFifoAndTradesAllocateShortLotNetAndGrossIndependently() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        new PortfolioBuilder().sell(security, "2020-03-01", shares(2), 201, 1, 0)
                        .buy(security, "2020-04-01", shares(1), 90).addTo(client);

        var result = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, result, 11, 11);
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-1)));
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED), is(eur(-1.01)));
    }

    private static void addCover(Portfolio depot, Security security, String date)
    {
        var cover = new PortfolioTransaction();
        cover.setType(PortfolioTransaction.Type.DELIVERY_INBOUND);
        cover.setDateTime(LocalDate.parse(date).atStartOfDay());
        cover.setSecurity(security);
        cover.setShares(shares(1));
        cover.setCurrencyCode(CurrencyUnit.EUR);
        cover.setAmount(90);
        depot.addTransaction(cover);
    }

    @Test
    public void testPerLotCoverDistributesTheConvertedAmount() throws TradeCollectorException
    {
        assertConvertedCover(null);
    }

    @Test
    public void testPerLotCoverWithLeadingZeroLotDistributesTheConvertedAmount() throws TradeCollectorException
    {
        assertConvertedCover(PortfolioTransaction.Type.DELIVERY_OUTBOUND);
    }

    @Test
    public void testZeroPurchaseDoesNotSetTheDirectionOfTheFirstRealLot() throws TradeCollectorException
    {
        assertConvertedCover(PortfolioTransaction.Type.DELIVERY_INBOUND);
    }

    private static void assertConvertedCover(PortfolioTransaction.Type zeroLot) throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder(CurrencyUnit.USD).addTo(client);
        var depot = new PortfolioBuilder().addTo(client);
        if (zeroLot != null)
            depot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 2).atStartOfDay(), CurrencyUnit.USD, 0,
                            security, 0, zeroLot, 0, 0));
        depot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 5).atStartOfDay(), CurrencyUnit.USD, 201,
                        security, shares(1), PortfolioTransaction.Type.DELIVERY_OUTBOUND, 0, 0));
        depot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 6).atStartOfDay(), CurrencyUnit.USD, 201,
                        security, shares(1), PortfolioTransaction.Type.DELIVERY_OUTBOUND, 0, 0));
        depot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 7).atStartOfDay(), CurrencyUnit.USD, 172,
                        security, shares(2), PortfolioTransaction.Type.DELIVERY_INBOUND, 0, 0));

        var result = record(client, security, Interval.of(LocalDate.of(2014, 12, 31), LocalDate.of(2015, 1, 16)));
        assertClosedTradeSums(client, security, result, 193, 193);
        var trades = new TradeCollector(client, new TestCurrencyConverter(), TradeGrouping.PER_LOT, new SnapshotCache())
                        .collect(security);
        assertEquals(List.of(73L, 72L), trades.stream().filter(t -> t.getShares() > 0)
                        .map(t -> t.getExitValue().getAmount()).toList());
    }

    @Test
    public void testOpenLongTradeUsesRealDirectionAfterZeroSale() throws TradeCollectorException
    {
        assertLongTradeAfterZeroSale(false, 173, 4);
    }

    @Test
    public void testClosedLongTradeUsesRealDirectionAfterZeroSale() throws TradeCollectorException
    {
        assertLongTradeAfterZeroSale(true, 211, 42);
    }

    private static void assertLongTradeAfterZeroSale(boolean closed, long exit, long gain)
                    throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder(CurrencyUnit.USD).addPrice("2015-01-16", Values.Quote.factorize(1))
                        .addTo(client);
        var longDepot = new PortfolioBuilder().addTo(client);
        var shortDepot = new PortfolioBuilder().addTo(client);
        shortDepot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 2).atStartOfDay(), CurrencyUnit.USD,
                        100, security, shares(1), PortfolioTransaction.Type.DELIVERY_OUTBOUND, 0, 0));
        longDepot.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 2).atStartOfDay(), CurrencyUnit.USD, 0,
                        security, 0, PortfolioTransaction.Type.DELIVERY_OUTBOUND, 0, 0));
        var opening = LocalDate.of(2015, 1, 5).atStartOfDay();
        longDepot.addTransaction(new PortfolioTransaction(opening, CurrencyUnit.USD, 201, security, shares(2),
                        PortfolioTransaction.Type.DELIVERY_INBOUND, 0, 0));
        if (closed)
            longDepot.addTransaction(new PortfolioTransaction(opening.plusDays(1), CurrencyUnit.USD, 251, security,
                            shares(2), PortfolioTransaction.Type.DELIVERY_OUTBOUND, 0, 0));

        for (var grouping : TradeGrouping.values())
        {
            var trade = new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache())
                            .collect(security).stream().filter(t -> t.getPortfolio() == longDepot && t.getShares() > 0)
                            .findFirst().orElseThrow();
            assertTrue(grouping.name(), trade.isLong());
            assertEquals(closed, trade.isClosed());
            assertEquals(opening, trade.getStart());
            assertEquals(169, trade.getEntryValue().getAmount());
            assertEquals(169, trade.getEntryValueWithoutTaxesAndFees().getAmount());
            assertEquals(exit, trade.getExitValue().getAmount());
            assertEquals(exit, trade.getExitValueWithoutTaxesAndFees().getAmount());
            assertEquals(gain, trade.getProfitLoss().getAmount());
            assertEquals(gain, trade.getProfitLossWithoutTaxesAndFees().getAmount());
            assertThat(trade.getReturn(), closeTo(gain / 169d, 1e-12));
            assertEquals(closed, trade.getClosingTransaction().isPresent());
            if (closed)
            {
                assertEquals(1, trade.getHoldingPeriod());
                assertEquals(opening.plusDays(1), trade.getClosingTransaction().orElseThrow().getTransaction().getDateTime());
            }
        }
    }

    @Test
    public void testTimedLongWithoutZeroLotKeepsOfficialClosingConvention() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sell(security, "2021-05-01", shares(1), 100).addTo(client);
        var depot = new PortfolioBuilder().buy(security, "2021-06-01T10:00", shares(10), 10000)
                        .sell(security, "2021-06-01", shares(10), 20000).addTo(client);
        var purchase = depot.getTransactions().getFirst();
        var sale = depot.getTransactions().getLast();

        for (var grouping : TradeGrouping.values())
        {
            var trade = new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache())
                            .collect(security).stream().filter(t -> t.getPortfolio() == depot).findFirst().orElseThrow();
            assertFalse(grouping.name(), trade.isLong());
            assertEquals(-10000, trade.getProfitLoss().getAmount());
            assertSame(purchase, trade.getClosingTransaction().orElseThrow().getTransaction());
            assertSame(sale, trade.getRealClosingTransaction().orElseThrow());
        }
    }

    @Test
    public void testLongTradeAssignedAfterZeroSaleRetainsItsRealClosingSplit() throws TradeCollectorException
    {
        assertCrossingLongTradeRetainsClosingSplit(true);
    }

    @Test
    public void testLongPartAtCrossingRetainsClosingSplitWithoutZeroLot() throws TradeCollectorException
    {
        assertCrossingLongTradeRetainsClosingSplit(false);
    }

    private static void assertCrossingLongTradeRetainsClosingSplit(boolean zeroLot) throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        var builder = new PortfolioBuilder();
        if (zeroLot)
            builder.outbound_delivery(security, "2021-05-01", 0, 0, 0, 0);
        var depot = builder.buy(security, "2021-06-01T10:00", shares(10), 5000)
                        .buy(security, "2021-06-01T11:00", shares(10), 5000)
                        .sell(security, "2021-06-01", shares(30), 30000).addTo(client);
        var sale = depot.getTransactions().getLast();
        var result = record(client, security,
                        Interval.of(LocalDate.of(2020, 12, 31), LocalDate.of(2021, 12, 31)));
        assertEquals(10000, result.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount());

        for (var grouping : TradeGrouping.values())
        {
            var trades = new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache())
                            .collect(security).stream().filter(t -> t.isClosed() && t.getShares() > 0).toList();
            int expectedLots = grouping == TradeGrouping.COMBINED ? 1 : 2;
            assertEquals(expectedLots, trades.size());
            assertEquals(grouping.name(), 10000, trades.stream().mapToLong(t -> t.getProfitLoss().getAmount()).sum());
            for (var trade : trades)
            {
                assertTrue(trade.isLong());
                var closing = trade.getClosingTransaction().orElseThrow().getTransaction();
                assertEquals(PortfolioTransaction.Type.SELL, closing.getType());
                assertEquals(shares(20 / expectedLots), closing.getShares());
                assertEquals(20000 / expectedLots, closing.getAmount());
                assertEquals(sale.getDateTime(), closing.getDateTime());
                assertSame(sale, trade.getRealClosingTransaction().orElseThrow());
                assertEquals(PortfolioTransaction.Type.BUY, trade.getLastTransaction().getTransaction().getType());
            }
        }
    }

    @Test
    public void testMovingAverageShortCostMatchesUnrealizedBasisAtHalfCent()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-04-02", Values.Quote.factorize(1)).addTo(client);
        new PortfolioBuilder().sell(security, "2020-03-01", shares(2), 201).buy(security, "2020-04-01", shares(1), 90)
                        .addTo(client);

        var r = record(client, security, Interval.of(YEAR_2020.getStart(), LocalDate.parse("2020-04-02")));
        assertEquals(10, r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains().getAmount());
        assertEquals(1, r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains().getAmount());
        assertEquals(-101, r.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED).getAmount());
    }

    @Test
    public void testLongZeroQuantityPurchaseKeepsRecordedCostBasis()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-05-01", Values.Quote.factorize(10)).addTo(client);
        new PortfolioBuilder().buy(security, "2020-03-01", shares(1), 1000).buy(security, "2020-03-02", 0, 123)
                        .addTo(client);

        var r = record(client, security, Interval.of(YEAR_2020.getStart(), LocalDate.parse("2020-05-01")));
        assertEquals(1123, r.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED).getAmount());
        assertEquals(-123, r.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount());
    }

    @Test
    public void testLongTransferClosesShortAtHistoricalCost()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        var from = new PortfolioBuilder(new Account("A")).buy(security, "2020-02-01", shares(100), amount(4000))
                        .addTo(client);
        var to = new PortfolioBuilder(new Account("B")).sell(security, "2020-03-01", shares(100), amount(5000))
                        .addTo(client);
        addTransfer(from, to, security, 100, 4500);

        var result = record(client, security, YEAR_2020);
        assertCost(result, eur(0));
        assertRealized(result, eur(1000));
    }

    @Test
    public void testTransferPreservesNetAndGrossOfMovedShortLot() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        var from = new PortfolioBuilder(new Account("A")).buy(security, "2020-03-01", shares(1), 90).addTo(client);
        var to = new PortfolioBuilder(new Account("B")).sell(security, "2020-03-02", shares(3), 302, 1, 0).addTo(client);
        addTransfer(from, to, security, 2, 2);
        addCover(from, security, "2020-05-01");

        var result = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, result, 22, 22);
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-1)));
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED), is(eur(-1.01)));
    }

    @Test
    public void testPartiallyMovedShortLotKeepsSeparatelyRoundedGrossAndNet() throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(1)).addTo(client);
        var from = new PortfolioBuilder(new Account("A")).addTo(client);
        var to = new PortfolioBuilder(new Account("B")).sell(security, "2020-03-02", shares(2), 201, 1, 0).addTo(client);
        addTransfer(from, to, security, 1, 1);
        addCover(from, security, "2020-05-01");

        var result = record(client, security, YEAR_2020);
        assertClosedTradeSums(client, security, result, 11, 11);
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(eur(-1)));
        assertThat(result.getCost(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED), is(eur(-1.01)));
    }

    @Test
    public void testShortTransferUsesRealLotsAfterZeroPurchase() throws TradeCollectorException
    {
        assertShortTransferAfterZeroDelivery(PortfolioTransaction.Type.DELIVERY_INBOUND);
    }

    @Test
    public void testShortTransferUsesRealLotsAfterZeroSale() throws TradeCollectorException
    {
        assertShortTransferAfterZeroDelivery(PortfolioTransaction.Type.DELIVERY_OUTBOUND);
    }

    private static void assertShortTransferAfterZeroDelivery(PortfolioTransaction.Type zeroLot)
                    throws TradeCollectorException
    {
        var client = new Client();
        var security = new SecurityBuilder(CurrencyUnit.USD).addTo(client);
        var from = new PortfolioBuilder().addTo(client);
        var to = new PortfolioBuilder().addTo(client);
        to.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 2).atStartOfDay(), CurrencyUnit.USD, 0,
                        security, 0, zeroLot, 0, 0));
        to.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 5).atStartOfDay(), CurrencyUnit.USD, 201,
                        security, shares(2), PortfolioTransaction.Type.DELIVERY_OUTBOUND, 1, 0));
        var transfer = new PortfolioTransferEntry(from, to);
        transfer.setDate(LocalDate.of(2015, 1, 6).atStartOfDay());
        transfer.setSecurity(security);
        transfer.setCurrencyCode(CurrencyUnit.USD);
        transfer.setShares(shares(1));
        transfer.setAmount(100);
        transfer.insert();
        from.addTransaction(new PortfolioTransaction(LocalDate.of(2015, 1, 7).atStartOfDay(), CurrencyUnit.USD, 90,
                        security, shares(1), PortfolioTransaction.Type.DELIVERY_INBOUND, 0, 0));

        var result = record(client, security,
                        Interval.of(LocalDate.of(2014, 12, 31), LocalDate.of(2015, 1, 16)));
        assertClosedTradeSums(client, security, result, 9, 9);
    }

    @Test
    public void testTransferWithoutAnyMatchingLotKeepsOfficialError()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        var from = new PortfolioBuilder(new Account("A")).addTo(client);
        var to = new PortfolioBuilder(new Account("B")).addTo(client);
        addTransfer(from, to, security, 1, 1);
        var collector = new TradeCollector(client, new TestCurrencyConverter());

        var exception = assertThrows(TradeCollectorException.class, () -> collector.collect(security));
        assertEquals(TradeCollectorException.Reason.NO_HOLDINGS_FOR_TRANSFER, exception.getReason());
    }

    private static void addTransfer(Portfolio from, Portfolio to, Security security, int shares, double value)
    {
        var transfer = new PortfolioTransferEntry(from, to);
        transfer.setSecurity(security);
        transfer.setDate(LocalDate.parse("2020-04-01").atStartOfDay());
        transfer.setShares(shares(shares));
        transfer.setCurrencyCode(CurrencyUnit.EUR);
        transfer.setAmount(amount(value));
        transfer.insert();
    }

    @Test
    public void testOffsettingPositionsHaveNoNetPurchaseQuote()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-05-01", Values.Quote.factorize(15)).addTo(client);
        new PortfolioBuilder(new Account("A")).buy(security, "2020-03-01", shares(1), 1000).addTo(client);
        new PortfolioBuilder(new Account("B")).sell(security, "2020-03-02", shares(1), 2000).addTo(client);

        var r = record(client, security, Interval.of(YEAR_2020.getStart(), LocalDate.parse("2020-05-01")));
        assertEquals(0, r.getSharesHeld().longValue());
        assertEquals(-1000, r.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED).getAmount());
        assertEquals(0, r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.INCLUDED).getAmount());
    }

    @Test
    public void testFractionalDeliveryCoverAfterSplitAtReportingBoundary()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2019-12-31", Values.Quote.factorize(24))
                        .addPrice("2020-12-31", Values.Quote.factorize(18)).addTo(client);
        // The 4:1 split adjusts the original delivery from 0.625 to 2.5 shares.
        new PortfolioBuilder().outbound_delivery(security, "2019-10-01", shares(2.5), 5000, 0, 0)
                        .inbound_delivery(security, "2020-06-01", shares(1.25), 2500).addTo(client);

        var r = record(client, security, YEAR_2020);
        assertEquals(-shares(1.25), r.getSharesHeld().longValue());
        for (var method : CostMethod.values())
        {
            assertEquals(500, r.getRealizedCapitalGains(method).getCapitalGains().getAmount());
            assertEquals(750, r.getUnrealizedCapitalGains(method).getCapitalGains().getAmount());
            assertEquals(-3000, r.getCost(method, TaxesAndFees.INCLUDED).getAmount());
        }
    }

    @Test
    public void testSelectedIntradayShortUsesExistingOriginalCandidate()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sellPrice(security, "2019-12-27", 1, 100)
                        .buyPrice(security, "2019-12-28", 1, 100).addTo(client);
        var selected = new PortfolioBuilder().sellPrice(security, "2020-03-01T09:00", 1, 150)
                        .buyPrice(security, "2020-03-01T12:00", 1, 100).addTo(client);

        var view = new PortfolioClientFilter(selected).filter(client);
        assertRealized(record(view, security, YEAR_2020), eur(50));
    }

    @Test
    public void testSelectedIntradayShortKeepsOfficialCostUntilOriginalCandidateExists()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sellPrice(security, "2020-06-02", 1, 100)
                        .buyPrice(security, "2020-06-03", 1, 100).addTo(client);
        var selected = new PortfolioBuilder().sellPrice(security, "2020-03-01T09:00", 1, 150)
                        .buyPrice(security, "2020-03-01T12:00", 1, 100).addTo(client);

        var view = new PortfolioClientFilter(selected).filter(client);
        assertRealized(record(view, security, YEAR_2020), eur(0));
    }

    @Test
    public void testEarlierIntradayTradeDoesNotMaskQualifiedTradeInReportPeriod()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sellPrice(security, "2020-05-01", 1, 100)
                        .buyPrice(security, "2020-05-02", 1, 100).addTo(client);
        var selected = new PortfolioBuilder().sellPrice(security, "2020-03-01T09:00", 1, 100)
                        .buyPrice(security, "2020-03-01T12:00", 1, 100)
                        .sellPrice(security, "2020-06-01T09:00", 1, 150)
                        .buyPrice(security, "2020-06-01T12:00", 1, 100).addTo(client);

        var view = new PortfolioClientFilter(selected).filter(client);
        var interval = Interval.of(LocalDate.parse("2020-05-31"), YEAR_2020.getEnd());
        assertRealized(record(view, security, interval), eur(50));
    }

    @Test
    public void testSelectedLongKeepsItsCalculatedPercentageWithOriginalShort()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sellPrice(security, "2019-12-27", 1, 100)
                        .buyPrice(security, "2019-12-28", 1, 100).addTo(client);
        var selected = new PortfolioBuilder().buyPrice(security, "2020-03-01T09:00", 1, 80)
                        .sellPrice(security, "2020-03-01T12:00", 1, 100).addTo(client);

        var view = new PortfolioClientFilter(selected, selected.getReferenceAccount()).filter(client);
        var result = record(view, security, YEAR_2020);
        assertRealized(result, eur(20));
        assertThat(result.getDeltaPercent(), closeTo(.25, 1e-12));
    }

    @Test
    public void testConcurrentSaleInAnotherDepotDoesNotPromoteWeightRounding()
    {
        var client = new Client();
        var security = new SecurityBuilder().addTo(client);
        new PortfolioBuilder().sell(security, "2019-12-28T10:00", 1, 100)
                        .buy(security, "2019-12-29T10:00", 1, 100).addTo(client);
        var first = new PortfolioBuilder().sell(security, "2020-01-01T09:00", 1, 100)
                        .buy(security, "2020-01-01T12:00", 1, 100).addTo(client);
        var second = new PortfolioBuilder().buy(security, "2019-12-31T01:00", 1, 100)
                        .buy(security, "2019-12-31T02:00", 1, 100)
                        .buy(security, "2019-12-31T03:00", 1, 100)
                        .buy(security, "2019-12-31T04:00", 1, 100)
                        .sell(security, "2020-01-01T09:00", 4, 300)
                        .buy(security, "2020-01-01T12:00", 4, 200).addTo(client);
        var filter = new PortfolioClientFilter(List.of(first, second),
                        List.of(first.getReferenceAccount(), second.getReferenceAccount()));
        filter.setWeight(first, Classification.ONE_HUNDRED_PERCENT / 4);
        filter.setWeight(second, Classification.ONE_HUNDRED_PERCENT / 4);

        var result = record(filter.filter(client), security, YEAR_2020);
        assertRealized(result, CostMethod.FIFO, TaxesAndFees.INCLUDED, eur(0));
        assertRealized(result, CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED, eur(.25));
        assertThat(result.getDeltaPercent(), closeTo(1d / 3, 1e-12));
    }

    @Test
    public void testZeroShareSaleWhileFlatPreservesLongCost()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(250)).addTo(client);
        new PortfolioBuilder(new Account("EUR")) //
                        .sell(security, "2020-02-01", 0, amount(1832.05)) //
                        .buy(security, "2020-03-01", shares(11), amount(2661.42)) //
                        .addTo(client);

        var result = record(client, security, YEAR_2020);
        for (var taxesAndFees : TaxesAndFees.values())
        {
            assertThat(result.getCost(CostMethod.MOVING_AVERAGE, taxesAndFees), is(eur(2661.42)));
            assertRealized(result, CostMethod.MOVING_AVERAGE, taxesAndFees, eur(1832.05));
            assertThat(result.getCost(CostMethod.FIFO, taxesAndFees), is(eur(2661.42)));
            assertRealized(result, CostMethod.FIFO, taxesAndFees, eur(0));
        }
    }
}
