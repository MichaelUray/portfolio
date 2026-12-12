package name.abuchen.portfolio.snapshot.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import java.util.Optional;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class OpenFifoTransferTest
{
    private static final LocalDate DATE = LocalDate.of(2020, 1, 1);
    private static final long SHARE = Values.Share.factorize(1);

    @Test
    public void leavesOpenFifoValuesEmptyWhenTransferBasisIsMissing()
    {
        var record = createRecord(false);

        assertEquals(2 * SHARE, record.getSharesHeld().longValue());
        assertTrue(record.getOpenFifoCost(TaxesAndFees.INCLUDED).isEmpty());
        assertTrue(record.getOpenFifoCapitalGains().isEmpty());
        assertTrue(record.explain(LazySecurityPerformanceRecord.Trails.FIFO_COST).isEmpty());
    }

    @Test
    public void recoversOpenFifoValuesAfterClosingTheTransferChain()
    {
        var record = createRecord(true);

        assertEquals(SHARE, record.getSharesHeld().longValue());
        assertEquals(Optional.of(Money.of("EUR", 8300)), record.getOpenFifoCost(TaxesAndFees.INCLUDED));
        assertEquals(Optional.of(Money.of("EUR", 800)),
                        record.getOpenFifoCapitalGains().map(CapitalGainsRecord::getCapitalGains));
    }

    private static LazySecurityPerformanceRecord createRecord(boolean reopen)
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var security = new SecurityBuilder().addPrice(DATE.plusDays(11).toString(), Values.Quote.factorize(91))
                        .addTo(client);
        var targetBuilder = new PortfolioBuilder(account).sell(security, DATE.plusDays(5).toString(), 2 * SHARE, 19200);
        if (reopen)
            targetBuilder.sell(security, DATE.plusDays(7).toString(), 2 * SHARE, 26000)
                            .buy(security, DATE.plusDays(9).toString(), SHARE, 8300);
        var target = targetBuilder.addTo(client);
        var intermediate = new PortfolioBuilder(account).addTo(client);
        var source = new PortfolioBuilder(account).sell(security, DATE.minusDays(5).toString(), SHARE, 8300)
                        .buy(security, DATE.minusDays(4).toString(), SHARE, 8300)
                        .buy(security, DATE.plusDays(1).toString(), 4 * SHARE, 33200).addTo(client);

        transfer(source, intermediate, security, 10);
        transfer(intermediate, target, security, 0);

        return LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(),
                        Interval.of(DATE.minusDays(2), DATE.plusDays(11))).getRecord(security).orElseThrow();
    }

    private static void transfer(Portfolio source, Portfolio target, Security security, int hour)
    {
        var entry = new PortfolioTransferEntry(source, target);
        entry.setSecurity(security);
        entry.setDate(DATE.plusDays(3).atTime(hour, 0));
        entry.setCurrencyCode("EUR");
        entry.setShares(4 * SHARE);
        entry.setAmount(44000);
        entry.insert();
    }
}
