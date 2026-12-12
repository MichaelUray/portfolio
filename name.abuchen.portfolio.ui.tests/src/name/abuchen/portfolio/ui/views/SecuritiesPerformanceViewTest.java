package name.abuchen.portfolio.ui.views;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Objects;

import org.eclipse.jface.layout.TableColumnLayout;
import org.eclipse.jface.preference.PreferenceStore;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Shell;
import org.junit.Test;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceRecord;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.ui.Messages;
import name.abuchen.portfolio.ui.util.viewers.Column;
import name.abuchen.portfolio.ui.util.viewers.ShowHideColumnHelper;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class SecuritiesPerformanceViewTest
{
    @Test
    public void deltaPercentColumnExplainsTheBlankCellOnlyForShortCandidates() throws ReflectiveOperationException
    {
        var client = new Client();
        var shortSecurity = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(9)).addTo(client);
        var longSecurity = new SecurityBuilder().addPrice("2020-12-31", Values.Quote.factorize(12)).addTo(client);
        new PortfolioBuilder().sell(shortSecurity, "2020-03-01", Values.Share.factorize(1), 1000)
                        .buy(longSecurity, "2020-03-02", Values.Share.factorize(1), 1000).addTo(client);
        var snapshot = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(),
                        Interval.of(LocalDate.parse("2019-12-31"), LocalDate.parse("2020-12-31")));
        var rowType = Arrays.stream(SecuritiesPerformanceView.class.getDeclaredClasses())
                        .filter(type -> type.getSimpleName().equals("RowElement")).findFirst().orElseThrow();
        var rowConstructor = Arrays.stream(rowType.getDeclaredConstructors())
                        .filter(c -> c.getParameterTypes()[1] == LazySecurityPerformanceRecord.class).findFirst()
                        .orElseThrow();
        rowConstructor.setAccessible(true);
        var shortRow = rowConstructor.newInstance(null, snapshot.getRecord(shortSecurity).orElseThrow());
        var longRow = rowConstructor.newInstance(null, snapshot.getRecord(longSecurity).orElseThrow());

        var view = mock(SecuritiesPerformanceView.class, CALLS_REAL_METHODS);
        doReturn(client).when(view).getClient();
        var shell = new Shell();
        try
        {
            var layout = new TableColumnLayout();
            shell.setLayout(layout);
            var viewer = new TableViewer(shell, SWT.FULL_SELECTION);
            var columns = new ShowHideColumnHelper("performance-test", new PreferenceStore(), viewer, layout);
            var columnsField = SecuritiesPerformanceView.class.getDeclaredField("recordColumns");
            columnsField.setAccessible(true);
            columnsField.set(view, columns);
            var addColumns = SecuritiesPerformanceView.class.getDeclaredMethod("addPerformanceColumns");
            addColumns.setAccessible(true);
            addColumns.invoke(view);

            var columnId = Column.class.getDeclaredMethod("getId");
            columnId.setAccessible(true);
            Column deltaPercentColumn = null;
            for (var column : columns.getColumns().toList())
            {
                boolean deltaPercent = "delta%".equals(columnId.invoke(column));
                column.setVisible(deltaPercent);
                if (deltaPercent)
                    deltaPercentColumn = column;
            }
            var labels = (ColumnLabelProvider) Objects.requireNonNull(deltaPercentColumn).getLabelProvider()
                            .get();
            assertTrue("The empty cell explains how the percentage is calculated",
                            labels.getToolTipText(shortRow) != null && !labels.getToolTipText(shortRow).isBlank());
            assertNull(labels.getToolTipText(longRow));

            columns.createColumns(true);
            viewer.setContentProvider(ArrayContentProvider.getInstance());
            viewer.setInput(new Object[] { shortRow, longRow });
            assertEquals(Messages.ColumnAbsolutePerformancePercent, viewer.getTable().getColumn(0).getText());
            assertEquals("", viewer.getTable().getItem(0).getText(0));
            assertEquals(Values.Percent2.format(0.2), viewer.getTable().getItem(1).getText(0));
        }
        finally
        {
            shell.dispose();
        }
    }
}
