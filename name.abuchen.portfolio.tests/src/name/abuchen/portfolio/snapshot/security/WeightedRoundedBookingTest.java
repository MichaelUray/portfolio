package name.abuchen.portfolio.snapshot.security;

import static org.junit.Assert.assertEquals;

import java.time.LocalDate;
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
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.filter.ClientClassificationFilter;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class WeightedRoundedBookingTest
{
    private static final LocalDate DATE = LocalDate.of(2020, 1, 1);
    private static final TestCurrencyConverter CONVERTER = new TestCurrencyConverter();

    @Test
    public void roundedOutTradesAreRealizedWithFeesAndTrail()
    {
        for (boolean classification : new boolean[] { false, true })
        {
            var fixture = new Fixture();
            fixture.trade(Type.SELL, 1, 1, 8, 2);
            fixture.trade(Type.BUY, 4, 1, 6, 2);
            var row = fixture.record(classification, 4);

            assertEquals(0, row.getSharesHeld().longValue());
            assertEquals(0, row.getMarketValue().getAmount());
            assertEquals(1, row.getDelta().getAmount());
            for (var method : CostMethod.values())
            {
                assertEquals(0, row.getCost(method, TaxesAndFees.INCLUDED).getAmount());
                assertEquals(0, row.getUnrealizedCapitalGains(method).getCapitalGains().getAmount());
                assertEquals(3, row.getRealizedCapitalGains(method).getCapitalGains().getAmount());
                assertEquals(1, row.getRealizedCapitalGains(method, TaxesAndFees.INCLUDED).getCapitalGains().getAmount());
            }
            assertEquals(2, row.getFees().getAmount());
            assertEquals(1, row.getRealizedCapitalGains(CostMethod.FIFO, TaxesAndFees.INCLUDED)
                            .getCapitalGainsTrail().getValue().getAmount());
            assertEquals(3, row.getRealizedCapitalGains(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED)
                            .getCapitalGainsTrail().getValue().getAmount());
        }
    }

    @Test
    public void weightedLongStillUsesTheLegacyCostAndRealizedGain()
    {
        for (boolean classification : new boolean[] { false, true })
        {
            var fixture = new Fixture();
            fixture.trade(Type.BUY, 1, 1, 6, 2);
            fixture.trade(Type.SELL, 4, 1, 8, 2);
            var row = fixture.record(classification, 4);
            var standard = LazySecurityPerformanceSnapshot.create(fixture.filtered(classification), CONVERTER,
                            Interval.of(DATE, DATE.plusDays(4))).getRecord(fixture.security).orElseThrow();

            assertEquals(standard.getSharesHeld(), row.getSharesHeld());
            assertEquals(standard.getDelta(), row.getDelta());
            for (var method : CostMethod.values())
            {
                assertEquals(standard.getCost(method, TaxesAndFees.INCLUDED), row.getCost(method, TaxesAndFees.INCLUDED));
                assertEquals(standard.getRealizedCapitalGains(method).getCapitalGains(),
                                row.getRealizedCapitalGains(method).getCapitalGains());
            }
        }
    }

    private static class Fixture
    {
        private final Client client = new Client();
        private final Account account = new AccountBuilder().deposit_(DATE.minusDays(1).atStartOfDay(), 10_000)
                        .addTo(client);
        private final Portfolio depot = new PortfolioBuilder(account).addTo(client);
        private final Security security = new SecurityBuilder()
                        .addPrice(DATE.toString(), Values.Quote.factorize(Values.Share.factorize(1) * .04))
                        .addTo(client);

        void trade(Type type, int day, long shares, long amount, long fee)
        {
            var entry = new BuySellEntry(depot, account);
            entry.setType(type);
            entry.setDate(DATE.plusDays(day).atTime(12, 0));
            entry.setSecurity(security);
            entry.setCurrencyCode("EUR");
            entry.setShares(shares);
            entry.setAmount(amount);
            entry.getPortfolioTransaction().addUnit(new Unit(Unit.Type.FEE, Money.of("EUR", fee)));
            entry.insert();
        }

        Client filtered(boolean classification)
        {
            int half = Classification.ONE_HUNDRED_PERCENT / 2;
            if (!classification)
                return new PortfolioClientFilter(client.getPortfolios(), client.getAccounts(),
                                Map.of(depot, half, account, half)).filter(client);

            var group = new Classification("weighted", "Weighted");
            group.addAssignment(new Classification.Assignment(security, half));
            group.addAssignment(new Classification.Assignment(account, half));
            return new ClientClassificationFilter(group).filter(client);
        }

        LazySecurityPerformanceRecord record(boolean classification, int end)
        {
            return LazySecurityPerformanceSnapshot.createForSecuritiesView(filtered(classification), CONVERTER,
                            Interval.of(DATE, DATE.plusDays(end))).getRecord(security).orElseThrow();
        }
    }
}
