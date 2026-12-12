package name.abuchen.portfolio.ui.views;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.eclipse.e4.ui.services.IStylingEngine;
import org.eclipse.jface.layout.TableColumnLayout;
import org.eclipse.jface.preference.PreferenceStore;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.CellLabelProvider;
import org.eclipse.jface.viewers.ColumnViewer;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.ViewerColumn;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.TableItem;
import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Adaptable;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ConfigurationSet.Configuration;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ReportingPeriod;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.snapshot.security.BaseSecurityPerformanceRecord;
import name.abuchen.portfolio.ui.Messages;
import name.abuchen.portfolio.ui.editor.AbstractFinanceView;
import name.abuchen.portfolio.ui.editor.PortfolioPart;
import name.abuchen.portfolio.ui.editor.ReportingPeriods;
import name.abuchen.portfolio.ui.selection.SelectionService;
import name.abuchen.portfolio.ui.util.ClientFilterDropDown;
import name.abuchen.portfolio.ui.util.ReportingPeriodDropDown;
import name.abuchen.portfolio.ui.util.viewers.ShowHideColumnHelper;

@SuppressWarnings("nls")
public class WeightedShortViewTest
{
    private static final LocalDate DATE = LocalDate.of(2021, 1, 3);

    @Test
    public void assetsDeltaColumnsShowTheJointDeltaAndExplainTheMissingPercent() throws ReflectiveOperationException
    {
        checkAssetColumns(50, 50, -5, -700, -400);
        checkAssetColumns(75, 25, -12.5, -1750, -600);
        checkAssetColumns(0, 100, 10, 1400, 0);
    }

    private void checkAssetColumns(int shortWeight, int longWeight, double shares, long value, long delta)
                    throws ReflectiveOperationException
    {
        var fixture = fixture(shortWeight, longWeight);
        var preferences = new PreferenceStore();
        var period = new ReportingPeriod.FromXtoY(DATE.minusDays(4), DATE);
        var earlier = new ReportingPeriod.FromXtoY(DATE.minusDays(4), DATE.minusDays(3));
        String visible = "0=120;5=120;delta=" + period.getCode() + "|120;delta%=" + period.getCode()
                        + "|120;delta%=" + earlier.getCode() + "|120;capitalgains%=" + period.getCode()
                        + "|120;capitalgainsmvavg%=" + period.getCode() + "|120";
        fixture.client().getSettings().getConfigurationSet(StatementOfAssetsViewer.class.getName())
                        .add(new Configuration("weighted-assets-test", visible));
        var shell = new Shell();
        try
        {
            var owner = mock(AbstractFinanceView.class);
            var part = mock(PortfolioPart.class);
            doReturn(part).when(owner).getPart();
            var reportingPeriods = mock(ReportingPeriods.class);
            doAnswer(ignored -> Stream.of(period, earlier)).when(reportingPeriods).stream();
            doReturn(reportingPeriods).when(part).getReportingPeriods();
            var assets = new StatementOfAssetsViewer(owner, fixture.client());
            setField(assets, "preference", preferences);
            setField(assets, "selectionService", mock(SelectionService.class));
            setField(assets, "stylingEngine", mock(IStylingEngine.class));
            assets.createControl(shell, false);
            assets.setInput(fixture.filter(), DATE, new TestCurrencyConverter());

            var field = StatementOfAssetsViewer.class.getDeclaredField("assets");
            field.setAccessible(true);
            var viewer = (TableViewer) field.get(assets);
            var candidate = assetRow(viewer, fixture.candidate());
            var ordinary = assetRow(viewer, fixture.ordinary());
            var percent = labelProvider(viewer, 3);
            assertEquals(Values.Share.format(Values.Share.factorize(shares)),
                            labelProvider(viewer, 0).getToolTipText(candidate.getData()));
            assertEquals("Market value", Values.Money.format(money(value), "EUR"), candidate.getText(1));
            assertEquals("Delta", Values.Money.format(money(delta), "EUR"), candidate.getText(2));
            assertEquals(shortWeight == 0 ? Values.Percent2.format(0.0) : "", candidate.getText(3));
            assertEquals(shortWeight == 0 ? null : Messages.ColumnAbsolutePerformancePercent_ShortUnavailable,
                            percent.getToolTipText(candidate.getData()));
            assertEquals(Values.Percent2.format(0.2), ordinary.getText(3));
            assertNull(percent.getToolTipText(ordinary.getData()));
            assertNull(labelProvider(viewer, 4).getToolTipText(candidate.getData()));
            for (int column : List.of(5, 6))
                assertTrue(viewer.getTable().getColumn(column).getToolTipText()
                                .contains(Messages.ColumnCapitalGainsShortPercent_Description));
        }
        finally
        {
            shell.dispose();
        }
    }

    @Test
    public void securitiesColumnsShowWeightedSharesMarketValueDeltaAndThePercentReason()
                    throws ReflectiveOperationException
    {
        checkSecuritiesColumns(50, 50, -5, -700, -400);
        checkSecuritiesColumns(75, 25, -12.5, -1750, -600);
        checkSecuritiesColumns(0, 100, 10, 1400, 0);
    }

    private void checkSecuritiesColumns(int shortWeight, int longWeight, double shares, long value, long delta)
                    throws ReflectiveOperationException
    {
        var fixture = fixture(shortWeight, longWeight);
        var preferences = new PreferenceStore();
        preferences.setValue("weighted-securities-test", "shares=120;mv=120;delta=120;delta%=120");
        preferences.setValue("SecuritiesPerformanceView@top", true);
        preferences.setValue("SecuritiesPerformanceView@bottom", true);
        var shell = new Shell();
        try
        {
            var layout = new TableColumnLayout();
            shell.setLayout(layout);
            var viewer = new TableViewer(shell, SWT.FULL_SELECTION);
            var columns = new ShowHideColumnHelper("weighted-securities-test", preferences, viewer, layout);
            var view = mock(SecuritiesPerformanceView.class, CALLS_REAL_METHODS);
            doReturn(fixture.client()).when(view).getClient();
            doReturn(preferences).when(view).getPreferenceStore();
            doNothing().when(view).setToContext(anyString(), any());
            var selectedFilter = mock(ClientFilterDropDown.class);
            doReturn(fixture.filter()).when(selectedFilter).getSelectedFilter();
            var reportingPeriod = mock(ReportingPeriodDropDown.class);
            doReturn(new ReportingPeriod.FromXtoY(DATE.minusDays(4), DATE)).when(reportingPeriod).getSelectedPeriod();
            setField(view, "factory", mock(ExchangeRateProviderFactory.class));
            setField(view, "clientFilter", selectedFilter);
            setField(view, "dropDown", reportingPeriod);
            setField(view, "recordColumns", columns);
            setField(view, "records", viewer);
            setField(view, "recordFilter", List.of());

            for (String methodName : List.of("createCommonColumns", "addPerformanceColumns"))
            {
                var method = SecuritiesPerformanceView.class.getDeclaredMethod(methodName);
                method.setAccessible(true);
                method.invoke(view);
            }
            columns.createColumns();
            viewer.setContentProvider(ArrayContentProvider.getInstance());
            view.reportingPeriodUpdated();

            var candidate = securitiesRow(viewer, fixture.candidate());
            var ordinary = securitiesRow(viewer, fixture.ordinary());
            var percent = labelProvider(viewer, 3);
            assertEquals(Values.Share.format(Values.Share.factorize(shares)),
                            labelProvider(viewer, 0).getToolTipText(candidate.getData()));
            assertEquals(Values.Money.format(money(value), "EUR"), candidate.getText(1));
            assertEquals(Values.Money.format(money(delta), "EUR"), candidate.getText(2));
            assertEquals(shortWeight == 0 ? Values.Percent2.format(0.0) : "", candidate.getText(3));
            assertEquals(shortWeight == 0 ? null : Messages.ColumnAbsolutePerformancePercent_ShortUnavailable,
                            percent.getToolTipText(candidate.getData()));
            assertEquals(Values.Percent2.format(0.2), ordinary.getText(3));
            assertNull(percent.getToolTipText(ordinary.getData()));
        }
        finally
        {
            shell.dispose();
        }
    }

    private TableItem securitiesRow(TableViewer viewer, Security security)
    {
        return Arrays.stream(viewer.getTable().getItems()).filter(item -> {
            var record = ((Adaptable) item.getData()).adapt(BaseSecurityPerformanceRecord.class);
            return record != null && record.getSecurity() == security;
        }).findFirst().orElseThrow();
    }

    private record Fixture(Client client, Security candidate, Security ordinary, PortfolioClientFilter filter)
    {
    }

    private Fixture fixture(int shortWeight, int longWeight)
    {
        var client = new Client();
        var account = new AccountBuilder().addTo(client);
        var candidate = new SecurityBuilder().addTo(client);
        var ordinary = new SecurityBuilder().addPrice("2021-01-03", Values.Quote.factorize(12)).addTo(client);
        var sold = new PortfolioBuilder(account).sellPrice(candidate, "2021-01-02", 20, 100).addTo(client);
        var bought = new PortfolioBuilder(account).buyPrice(candidate, "2021-01-03", 10, 140)
                        .buyPrice(ordinary, "2021-01-02", 2, 10).addTo(client);
        int scale = Classification.ONE_HUNDRED_PERCENT / 100;
        var portfolios = shortWeight == 0 ? List.of(bought) : List.of(sold, bought);
        var filter = new PortfolioClientFilter(portfolios, List.of(account),
                        Map.of(sold, shortWeight * scale, bought, longWeight * scale));
        return new Fixture(client, candidate, ordinary, filter);
    }

    private TableItem assetRow(TableViewer viewer, Security security)
    {
        return Arrays.stream(viewer.getTable().getItems())
                        .filter(item -> ((StatementOfAssetsViewer.Element) item.getData()).getSubject() == security)
                        .findFirst().orElseThrow();
    }

    private void setField(Object target, String name, Object value) throws ReflectiveOperationException
    {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private CellLabelProvider labelProvider(TableViewer viewer, int index)
                    throws ReflectiveOperationException
    {
        var method = ColumnViewer.class.getDeclaredMethod("getViewerColumn", int.class);
        method.setAccessible(true);
        var accessor = ViewerColumn.class.getDeclaredMethod("getLabelProvider");
        accessor.setAccessible(true);
        return (CellLabelProvider) accessor.invoke(method.invoke(viewer, index));
    }

    private static Money money(long amount)
    {
        return Money.of("EUR", Values.Amount.factorize(amount));
    }
}
