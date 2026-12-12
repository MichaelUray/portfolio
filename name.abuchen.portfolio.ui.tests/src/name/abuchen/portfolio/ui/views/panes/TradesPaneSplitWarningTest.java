package name.abuchen.portfolio.ui.views.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.e4.core.contexts.ContextInjectionFactory;
import org.eclipse.e4.core.contexts.EclipseContextFactory;
import org.eclipse.e4.ui.services.IStylingEngine;
import org.eclipse.jface.action.ActionContributionItem;
import org.eclipse.jface.action.MenuManager;
import org.eclipse.jface.action.ToolBarManager;
import org.eclipse.jface.preference.PreferenceStore;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.SaveFlag;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.ui.UIConstants;
import name.abuchen.portfolio.ui.editor.AbstractFinanceView;
import name.abuchen.portfolio.ui.util.DropDown;
import name.abuchen.portfolio.ui.wizards.splits.StockSplitModel;

@RunWith(Parameterized.class)
@SuppressWarnings("nls")
public class TradesPaneSplitWarningTest
{
    @Parameterized.Parameters(name = "{0}")
    public static List<TradeGrouping> groupings()
    {
        return List.of(TradeGrouping.COMBINED, TradeGrouping.PER_LOT);
    }

    private final TradeGrouping grouping;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    public TradesPaneSplitWarningTest(TradeGrouping grouping)
    {
        this.grouping = grouping;
    }

    @Test
    public void selectingAControlSecurityOrClearingTheSelectionFreesTheWarningRow() throws Exception
    {
        assumeTrue("The trades view requires an SWT display", switch (SWT.getPlatform())
        {
            case "gtk" -> System.getenv("DISPLAY") != null || System.getenv("WAYLAND_DISPLAY") != null;
            case "cocoa" -> Display.getCurrent() != null;
            default -> true;
        });

        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var affected = new SecurityBuilder().addTo(client);
        var control = new SecurityBuilder().addTo(client);
        var saleDate = LocalDate.of(2021, 1, 24);
        var splitDate = LocalDate.of(2021, 2, 15);
        var depot = new PortfolioBuilder(account).buy(affected, "2021-01-02", 300_000_000L, 300)
                        .sell(affected, saleDate.toString(), 300_000_001L, 900)
                        .buy(control, "2021-01-03", 400_000_000L, 800)
                        .buy(control, "2021-01-04", 100_000_000L, 220).addTo(client);
        depot.setName("Synthetisches Testdepot");

        var split = new StockSplitModel(client, affected);
        split.setExDate(splitDate);
        split.setOldShares(BigDecimal.valueOf(3));
        split.applyChanges();
        verifySelection(client, affected, control, saleDate, splitDate);

        var file = folder.newFile("trade-pane.xml");
        ClientFactory.exportAs(client, file, null, EnumSet.of(SaveFlag.XML));
        var reopened = ClientFactory.load(file, null, new NullProgressMonitor());
        verifySelection(reopened, reopened.getSecurities().get(0), reopened.getSecurities().get(1), saleDate, splitDate);
    }

    private void verifySelection(Client client, Security affected, Security control, LocalDate saleDate,
                    LocalDate splitDate)
    {
        var depot = client.getPortfolios().getFirst();
        var view = mock(AbstractFinanceView.class);
        when(view.getClient()).thenReturn(client);
        when(view.getPreferenceStore()).thenReturn(new PreferenceStore());
        when(view.getStylingEngine()).thenReturn(mock(IStylingEngine.class));
        var context = EclipseContextFactory.create();
        context.set(UIConstants.Context.ACTIVE_CLIENT, client);
        context.set(AbstractFinanceView.class, view);
        context.set(ExchangeRateProviderFactory.class, new ExchangeRateProviderFactory(client));

        var shell = new Shell();
        try
        {
            shell.setLayout(new FillLayout());
            shell.setSize(1000, 400);
            var pane = ContextInjectionFactory.make(TradesPane.class, context);
            var contents = (Composite) pane.createViewControl(shell);
            var warning = Arrays.stream(contents.getChildren()).filter(Label.class::isInstance)
                            .map(Label.class::cast).findFirst().orElse(null);
            assertNotNull("The trades view has a row for the rounding warning", warning);
            var tableHost = Arrays.stream(contents.getChildren()).filter(Composite.class::isInstance)
                            .map(Composite.class::cast).findFirst().orElseThrow();
            var table = Arrays.stream(tableHost.getChildren()).filter(Table.class::isInstance)
                            .map(Table.class::cast).findFirst().orElseThrow();
            shell.open();
            shell.layout(true, true);
            chooseGrouping(pane);

            var withoutWarning = tableHost.getBounds();
            pane.setInput(affected);
            assertTrue("The warning is immediately visible for the selected security", warning.getVisible());
            assertFalse(((GridData) warning.getLayoutData()).exclude);
            assertTrue(warning.getText().contains(depot.getName()));
            assertTrue(warning.getText().contains(Values.Date.format(saleDate)));
            assertTrue(warning.getText().contains(Values.Date.format(splitDate)));
            assertTrue(tableHost.getBounds().height < withoutWarning.height);
            assertEquals(1, table.getItemCount());

            pane.setInput(control);
            assertHidden(warning);
            assertEquals(withoutWarning, tableHost.getBounds());
            assertEquals(grouping == TradeGrouping.COMBINED ? 1 : 2, table.getItemCount());

            pane.setInput(affected);
            assertTrue(warning.getVisible());
            pane.setInput(null);
            assertHidden(warning);
            assertEquals(withoutWarning, tableHost.getBounds());
            assertEquals(0, table.getItemCount());
        }
        finally
        {
            shell.dispose();
            context.dispose();
        }
    }

    private void chooseGrouping(TradesPane pane)
    {
        var toolBar = new ToolBarManager();
        var menu = new MenuManager();
        try
        {
            pane.addButtons(toolBar);
            var options = Arrays.stream(toolBar.getItems()).filter(DropDown.class::isInstance)
                            .map(DropDown.class::cast).findFirst().orElseThrow();
            options.getMenuListener().menuAboutToShow(menu);
            Arrays.stream(menu.getItems()).filter(ActionContributionItem.class::isInstance)
                            .map(ActionContributionItem.class::cast).map(ActionContributionItem::getAction)
                            .filter(action -> grouping.getLabel().equals(action.getText()))
                            .findFirst().orElseThrow().run();
        }
        finally
        {
            menu.dispose();
            toolBar.dispose();
        }
    }

    private static void assertHidden(Label warning)
    {
        assertFalse(warning.getVisible());
        assertTrue(((GridData) warning.getLayoutData()).exclude);
        assertEquals("", warning.getText());
    }
}
