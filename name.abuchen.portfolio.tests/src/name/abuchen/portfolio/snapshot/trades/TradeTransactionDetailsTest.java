package name.abuchen.portfolio.snapshot.trades;

import static name.abuchen.portfolio.junit.PortfolioBuilder.sharesOf;
import static org.junit.Assert.assertEquals;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.security.SnapshotCache;

@SuppressWarnings("nls")
public class TradeTransactionDetailsTest
{
    private record Detail(Money gross, Quote quote)
    {
    }

    @Test
    public void combinedCrossingUsesAllocatedGrossAmountAndQuote() throws TradeCollectorException
    {
        assertCrossingDetails(CurrencyUnit.EUR, TradeGrouping.COMBINED, 199,
                        List.of(detail(CurrencyUnit.EUR, 199, 0.995), detail(CurrencyUnit.EUR, 100, 1)));
    }

    @Test
    public void crossingPerLotUsesAllocatedGrossAmountAndQuote() throws TradeCollectorException
    {
        assertCrossingDetails(CurrencyUnit.EUR, TradeGrouping.PER_LOT, 199,
                        List.of(detail(CurrencyUnit.EUR, 100, 1), detail(CurrencyUnit.EUR, 99, 0.99),
                                        detail(CurrencyUnit.EUR, 100, 1)));
    }

    @Test
    public void foreignCurrencyDetailsUseOriginalBookingCurrency() throws TradeCollectorException
    {
        assertCrossingDetails(CurrencyUnit.USD, TradeGrouping.COMBINED, 267,
                        List.of(detail(CurrencyUnit.USD, 199, 0.995), detail(CurrencyUnit.USD, 100, 1)));
        assertCrossingDetails(CurrencyUnit.USD, TradeGrouping.PER_LOT, 267,
                        List.of(detail(CurrencyUnit.USD, 100, 1), detail(CurrencyUnit.USD, 99, 0.99),
                                        detail(CurrencyUnit.USD, 100, 1)));
    }

    @Test
    public void ordinaryTradeUsesTheBookedGrossAmountAndQuote() throws TradeCollectorException
    {
        var client = new Client();
        Security security = new SecurityBuilder().addTo(client);
        var portfolio = new PortfolioBuilder().buy(security, "2015-01-05", sharesOf(2), 200).addTo(client);
        var sale = sale(security, CurrencyUnit.USD, 2);
        portfolio.addTransaction(sale);

        for (var grouping : TradeGrouping.values())
        {
            var trade = collect(client, security, grouping).getFirst();
            assertEquals(new Detail(sale.getGrossValue(), sale.getGrossPricePerShare()),
                            readDetail(trade.getClosingTransaction().orElseThrow()));
            assertEquals(detail(CurrencyUnit.USD, 299, 1.495), readDetail(trade.getClosingTransaction().orElseThrow()));
        }
    }

    private static void assertCrossingDetails(String currency, TradeGrouping grouping, long expectedEuroGross,
                    List<Detail> expectedDetails) throws TradeCollectorException
    {
        var client = new Client();
        Security security = new SecurityBuilder().addPrice("2015-01-07", Values.Quote.factorize(1)).addTo(client);
        var portfolio = new PortfolioBuilder().buy(security, "2015-01-05", sharesOf(1), 100)
                        .buy(security, "2015-01-06", sharesOf(1), 100).addTo(client);
        var sale = sale(security, currency, 3);
        portfolio.addTransaction(sale);

        var trades = collect(client, security, grouping);
        var saleLegs = new ArrayList<Detail>();
        long euroGross = 0;
        for (var trade : trades)
        {
            if (trade.isClosed())
            {
                saleLegs.add(readDetail(trade.getClosingTransaction().orElseThrow()));
                euroGross += trade.getExitValueWithoutTaxesAndFees().getAmount();
                assertEquals(CurrencyUnit.EUR, trade.getExitValueWithoutTaxesAndFees().getCurrencyCode());
            }
            else
            {
                saleLegs.add(readDetail(trade.getLastTransaction()));
            }
        }

        assertEquals(expectedEuroGross, euroGross);
        assertEquals(expectedDetails, saleLegs);
        assertEquals(detail(currency, 299, 0.99666667),
                        new Detail(sale.getGrossValue(), sale.getGrossPricePerShare()));
    }

    private static PortfolioTransaction sale(Security security, String currency, int shares)
    {
        var tx = new PortfolioTransaction(LocalDateTime.parse("2015-01-07T10:00"), currency, 298, security,
                        sharesOf(shares), Type.SELL, 1, 0);
        if (CurrencyUnit.USD.equals(currency))
            tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, Money.of(currency, 299), Money.of(CurrencyUnit.EUR, 400),
                            new BigDecimal("0.7475")));
        return tx;
    }

    private static List<Trade> collect(Client client, Security security, TradeGrouping grouping)
                    throws TradeCollectorException
    {
        return new TradeCollector(client, new TestCurrencyConverter(), grouping, new SnapshotCache()).collect(security);
    }

    private static Detail readDetail(TransactionPair<PortfolioTransaction> leg)
    {
        return new Detail(Trade.getTransactionGrossValue(leg), Trade.getTransactionGrossPricePerShare(leg));
    }

    private static Detail detail(String currency, long gross, double quote)
    {
        return new Detail(Money.of(currency, gross), Quote.of(currency, Values.Quote.factorize(quote)));
    }
}
