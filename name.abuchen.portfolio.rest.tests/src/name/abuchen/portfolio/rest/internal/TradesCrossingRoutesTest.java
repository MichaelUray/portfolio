package name.abuchen.portfolio.rest.internal;

import static name.abuchen.portfolio.junit.PortfolioBuilder.amountOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.sharesOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.rest.ApiRoutes;
import name.abuchen.portfolio.rest.ClientStore;
import name.abuchen.portfolio.rest.FileAccessRegistry;
import name.abuchen.portfolio.rest.PairingService;
import name.abuchen.portfolio.rest.testsupport.FakeHost;

@RunWith(Parameterized.class)
@SuppressWarnings("nls")
public class TradesCrossingRoutesTest
{
    @Parameterized.Parameters(name = "{0}")
    public static List<String> groupings()
    {
        return List.of("combined", "per-lot");
    }

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final String grouping;
    private Client client;
    private Security instrument;
    private IEclipsePreferences node;
    private Router router;
    private String filePath;
    private String instrumentPath;

    public TradesCrossingRoutesTest(String grouping)
    {
        this.grouping = grouping;
    }

    @Before
    public void setUp()
    {
        client = new Client();
        instrument = new SecurityBuilder().addPrice("2026-11-04", Values.Quote.factorize(130)).addTo(client);
        instrument.setName("ACME");

        String path = folder.getRoot().toPath().resolve("trades.portfolio").toString();
        node = InstanceScope.INSTANCE.getNode("rest-trades-test-" + UUID.randomUUID());
        var registry = new FileAccessRegistry(node);
        registry.setEnabled(path, true);
        filePath = "/v1/files/" + registry.byPath(path).orElseThrow().uuid();
        instrumentPath = filePath + "/instruments/" + instrument.getUUID();

        var host = new FakeHost(List.of(new FakeHost.FakeOpenFile(path, "Trades", client)));
        router = ApiRoutes.create(registry, host,
                        new PairingService(new ClientStore(folder.getRoot().toPath()), host));
    }

    @After
    public void tearDown() throws Exception
    {
        node.removeNode();
    }

    @Test
    public void testLongToShort() throws Exception
    {
        var portfolio = openShort();

        for (String path : List.of(filePath, instrumentPath))
        {
            assertTrade(singleTrade(path, "closed", "fifo"), "closed", "long", 10, 1000, 1500, 500);
            assertTrade(singleTrade(path, "open", "fifo"), "open", "short", 5, 750, 650, 100);

            var average = singleTrade(path, "open", "moving-average");
            assertThat(average.get("direction").getAsString(), is("short"));
            assertThat(average.get("shares").getAsDouble(), is(5d));
            assertThat(amount(average, "exitValue"), is(650d));
            for (String field : List.of("entryValue", "profitLoss", "return"))
                assertThat(field, average.get(field).isJsonNull(), is(true));
        }

        close(portfolio, Type.BUY, 600);
        assertClosed("short", 750, 600, 150);
    }

    @Test
    public void testShortToLong() throws Exception
    {
        var portfolio = new PortfolioBuilder() //
                        .sell(instrument, "2026-11-02", sharesOf(10), amountOf(1000)) //
                        .buy(instrument, "2026-11-03", sharesOf(15), amountOf(1200)) //
                        .addTo(client);

        for (String path : List.of(filePath, instrumentPath))
        {
            assertTrade(singleTrade(path, "closed", "fifo"), "closed", "short", 10, 1000, 800, 200);
            assertTrade(singleTrade(path, "open", "fifo"), "open", "long", 5, 400, 650, 250);
        }

        close(portfolio, Type.SELL, 450);
        assertClosed("long", 400, 450, 50);
    }

    @Test
    public void testPartialResponseKeepsTheTradeAndNamesTheWarning() throws Exception
    {
        openShort();
        var broken = new SecurityBuilder().addTo(client);
        broken.setName("BROKEN");
        new PortfolioBuilder() //
                        .buy(broken, "2026-11-02", sharesOf(1), amountOf(100)) //
                        .sell(broken, "2026-11-03T10:00", sharesOf(2), amountOf(200)) //
                        .buy(broken, "2026-11-03T12:00", sharesOf(1), amountOf(100)) //
                        .addTo(client);

        var file = get(filePath, "open", "fifo");
        var warning = file.getAsJsonArray("warnings");
        assertThat(warning.size(), is(1));
        assertThat(warning.get(0).getAsJsonObject().get("code").getAsString(), is("missing-holdings-for-sell"));
        assertThat(warning.get(0).getAsJsonObject().getAsJsonObject("instrument").get("uuid").getAsString(),
                        is(broken.getUUID()));
        assertThat(file.getAsJsonArray("items").size(), is(1));

        var trade = singleTrade(instrumentPath, "open", "fifo");
        assertTrade(trade, "open", "short", 5, 750, 650, 100);
        assertThat(file.getAsJsonArray("items").get(0).getAsJsonObject(), is(trade));
    }

    private Portfolio openShort()
    {
        return new PortfolioBuilder() //
                        .buy(instrument, "2026-11-02", sharesOf(10), amountOf(1000)) //
                        .sell(instrument, "2026-11-03", sharesOf(15), amountOf(2250)) //
                        .addTo(client);
    }

    private void close(Portfolio portfolio, Type type, int amount)
    {
        var entry = new BuySellEntry(portfolio, portfolio.getReferenceAccount());
        entry.setType(type);
        entry.setDate(LocalDateTime.of(2026, 11, 5, 0, 0));
        entry.setSecurity(instrument);
        entry.setShares(sharesOf(5));
        entry.setCurrencyCode(CurrencyUnit.EUR);
        entry.setAmount(amountOf(amount));
        entry.insert();
    }

    private void assertClosed(String direction, double entry, double exit, double profit) throws Exception
    {
        for (String path : List.of(filePath, instrumentPath))
        {
            var closed = tradeByDirection(path, direction);
            assertTrade(closed, "closed", direction, 5, entry, exit, profit);
            assertThat(closed.get("end").getAsString(), is("2026-11-05T00:00:00"));
            var open = get(path, "open", "fifo");
            assertThat(open.getAsJsonArray("items").size(), is(0));
            assertThat(open.getAsJsonArray("warnings").size(), is(0));
        }
    }

    private JsonObject tradeByDirection(String path, String direction) throws Exception
    {
        var response = get(path, "closed", "fifo");
        assertThat(response.getAsJsonArray("warnings").size(), is(0));
        var items = response.getAsJsonArray("items");
        assertThat(items.size(), is(2));
        for (var item : items)
        {
            if (item.getAsJsonObject().get("direction").getAsString().equals(direction))
                return item.getAsJsonObject();
        }
        throw new AssertionError("Missing closed trade: " + direction);
    }

    private JsonObject singleTrade(String path, String status, String costMethod) throws Exception
    {
        var response = get(path, status, costMethod);
        assertThat(response.getAsJsonArray("warnings").size(), is(0));
        var items = response.getAsJsonArray("items");
        assertThat(items.size(), is(1));
        return items.get(0).getAsJsonObject();
    }

    private JsonObject get(String path, String status, String costMethod) throws Exception
    {
        path += "/trades";
        var match = router.match("GET", path);
        var query = Request.parseQuery("grouping=" + grouping + "&status=" + status + "&costMethod=" + costMethod);
        var response = match.handler().handle(new Request("GET", path, match.pathParams(), query, new byte[0]));
        assertThat(response.status(), is(200));
        var result = JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8)).getAsJsonObject();
        assertThat(result.get("valuationDate").getAsString(), is(LocalDate.now().toString()));
        return result;
    }

    private static void assertTrade(JsonObject trade, String status, String direction, double shares, double entry,
                    double exit, double profit)
    {
        assertThat(trade.get("status").getAsString(), is(status));
        assertThat(trade.get("direction").getAsString(), is(direction));
        assertThat(trade.get("shares").getAsDouble(), is(shares));
        assertThat(amount(trade, "entryValue"), is(entry));
        assertThat(amount(trade, "exitValue"), is(exit));
        assertThat(amount(trade, "profitLoss"), is(profit));
        assertThat(trade.get("end").isJsonNull(), is("open".equals(status)));
    }

    private static double amount(JsonObject trade, String field)
    {
        return trade.getAsJsonObject(field).get("value").getAsDouble();
    }
}
