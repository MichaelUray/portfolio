package name.abuchen.portfolio.snapshot.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.time.LocalDate;
import java.util.Map;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.util.Interval;

public class WeightedSuppliedValuationTest
{
    private static final LocalDate DATE = LocalDate.of(2020, 1, 1);
    private static final Interval WINDOW = Interval.of(DATE, DATE.plusDays(2));
    private static final TestCurrencyConverter CONVERTER = new TestCurrencyConverter();

    @Test
    public void suppliedValuationsUseTheSameJointQuoteAndRoundedBookings()
    {
        var fixture = createView(true);
        var supplied = suppliedRecord(fixture);
        var securities = securitiesRecord(fixture);

        for (var record : new LazySecurityPerformanceRecord[] { supplied, securities })
        {
            assertEquals(-6, record.getSharesHeld().longValue());
            assertEquals(-10, record.getMarketValue().getAmount());
            assertEquals(-6, record.getDelta().getAmount());
            assertEquals(-6, record.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount());
            assertEquals(-6, record.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains().getAmount());
        }

        for (boolean fifo : new boolean[] { true, false })
            assertEquals(-6, new ClientPerformanceSnapshot(fixture.client(), CONVERTER, WINDOW, fifo)
                            .getAbsoluteDelta().getAmount());
    }

    @Test
    public void futureShortKeepsTheOfficialLongValuationInBothViews()
    {
        var fixture = createView(false);
        var supplied = suppliedRecord(fixture);
        var securities = securitiesRecord(fixture);
        var general = LazySecurityPerformanceSnapshot.create(fixture.client(), CONVERTER, WINDOW)
                        .getRecord(fixture.security()).orElseThrow();

        for (var record : new LazySecurityPerformanceRecord[] { supplied, securities })
        {
            assertEquals(general.getSharesHeld(), record.getSharesHeld());
            assertEquals(general.getMarketValue(), record.getMarketValue());
            assertEquals(general.getDelta(), record.getDelta());
            assertNotNull(record.getDeltaPercent());
            assertEquals(general.getDeltaPercent(), record.getDeltaPercent());
        }
    }

    private record Fixture(Client client, Security security)
    {
    }

    private Fixture createView(boolean shortInWindow)
    {
        var client = new Client();
        var account = new AccountBuilder().deposit_(DATE.minusDays(1).atStartOfDay(), 10_000).addTo(client);
        var security = new SecurityBuilder().addTo(client);
        var first = new PortfolioBuilder(account);
        var second = new PortfolioBuilder(account);
        String trade = DATE.plusDays(1).toString();
        if (shortInWindow)
        {
            first.sell(security, trade, 3, 5);
            second.sell(security, trade, 7, 5);
        }
        else
        {
            first.buy(security, trade, 3, 5).sell(security, DATE.plusDays(4).toString(), 10, 20);
            second.buy(security, trade, 7, 5);
        }
        var a = first.addTo(client);
        var b = second.addTo(client);
        int half = Classification.ONE_HUNDRED_PERCENT / 2;
        return new Fixture(new PortfolioClientFilter(client.getPortfolios(), client.getAccounts(),
                        Map.of(a, half, b, half, account, half)).filter(client), security);
    }

    private LazySecurityPerformanceRecord suppliedRecord(Fixture fixture)
    {
        var opening = ClientSnapshot.create(fixture.client(), CONVERTER, WINDOW.getStart());
        var closing = ClientSnapshot.create(fixture.client(), CONVERTER, WINDOW.getEnd());
        return LazySecurityPerformanceSnapshot.create(fixture.client(), CONVERTER, WINDOW, opening, closing)
                        .getRecord(fixture.security()).orElseThrow();
    }

    private LazySecurityPerformanceRecord securitiesRecord(Fixture fixture)
    {
        return LazySecurityPerformanceSnapshot.createForSecuritiesView(fixture.client(), CONVERTER, WINDOW)
                        .getRecord(fixture.security()).orElseThrow();
    }
}
