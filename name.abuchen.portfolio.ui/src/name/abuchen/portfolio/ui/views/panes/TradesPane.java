package name.abuchen.portfolio.ui.views.panes;

import java.text.MessageFormat;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.eclipse.jface.action.Separator;
import org.eclipse.jface.action.ToolBarManager;
import org.eclipse.jface.layout.GridDataFactory;
import org.eclipse.jface.layout.GridLayoutFactory;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;

import name.abuchen.portfolio.model.Adaptor;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ShortCandidates.LegacySplitBalance;
import name.abuchen.portfolio.snapshot.security.SnapshotCache;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;
import name.abuchen.portfolio.snapshot.trades.TradeCollectorException;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.ui.Images;
import name.abuchen.portfolio.ui.Messages;
import name.abuchen.portfolio.ui.PortfolioPlugin;
import name.abuchen.portfolio.ui.UIConstants;
import name.abuchen.portfolio.ui.editor.AbstractFinanceView;
import name.abuchen.portfolio.ui.util.DropDown;
import name.abuchen.portfolio.ui.util.LabelOnly;
import name.abuchen.portfolio.ui.util.SimpleAction;
import name.abuchen.portfolio.ui.util.TableViewerCSVExporter;
import name.abuchen.portfolio.ui.views.TradesTableViewer;

public class TradesPane implements InformationPanePage
{
    private static final String PREF_TRADE_GROUPING = TradesPane.class.getSimpleName() + "-tradeGrouping"; //$NON-NLS-1$

    @Inject
    @Named(UIConstants.Context.ACTIVE_CLIENT)
    private Client client;

    @Inject
    private AbstractFinanceView view;

    @Inject
    private ExchangeRateProviderFactory factory;

    private TradesTableViewer trades;

    private Label splitWarning;

    private Security source;

    private TradeGrouping grouping;

    @Override
    public String getLabel()
    {
        return Messages.SecurityTabTrades;
    }

    @Override
    public Control createViewControl(Composite parent)
    {
        var container = new Composite(parent, SWT.NONE);
        GridLayoutFactory.fillDefaults().generateLayout(container);

        splitWarning = new Label(container, SWT.WRAP);
        GridDataFactory.fillDefaults().grab(true, false).applyTo(splitWarning);
        showSplitWarning(Optional.empty());

        trades = new TradesTableViewer(view);
        var control = trades.createViewControl(container, TradesTableViewer.ViewMode.SINGLE_SECURITY);
        GridDataFactory.fillDefaults().grab(true, true).applyTo(control);
        return container;
    }

    @Override
    public void addButtons(ToolBarManager toolBar)
    {
        toolBar.add(new SimpleAction(Messages.MenuExportData, Images.EXPORT,
                        a -> new TableViewerCSVExporter(trades.getTableViewer()).export(getLabel(), source)));

        toolBar.add(new DropDown(Messages.MenuShowHideColumns, Images.CONFIG, SWT.NONE, manager -> {
            trades.getShowHideColumnHelper().menuAboutToShow(manager);

            manager.add(new Separator());
            manager.add(new LabelOnly(Messages.LabelTradeGrouping));

            for (TradeGrouping tradeGrouping : TradeGrouping.values())
            {
                var action = new SimpleAction(tradeGrouping.getLabel(), a -> {
                    grouping = tradeGrouping;
                    view.getPreferenceStore().setValue(PREF_TRADE_GROUPING, tradeGrouping.name());
                    onRecalculationNeeded();
                });
                action.setChecked(tradeGrouping == getGrouping());
                manager.add(action);
            }
        }));
    }

    private TradeGrouping getGrouping()
    {
        if (grouping == null)
            grouping = TradeGrouping.fromString(view.getPreferenceStore().getString(PREF_TRADE_GROUPING));

        return grouping;
    }

    @Override
    public void setInput(Object input)
    {
        source = Adaptor.adapt(Security.class, input);

        if (trades == null)
            return;

        if (source != null)
        {
            CurrencyConverter converter = new CurrencyConverterImpl(factory, client.getBaseCurrency());
            var collector = new TradeCollector(client, converter, getGrouping(), new SnapshotCache());
            showSplitWarning(collector.getPossibleLegacySplitRounding(source));

            try
            {
                trades.setInput(collector.collect(source));
            }
            catch (TradeCollectorException e)
            {
                // for now: do not show any trades (or rather: remove the
                // existing trades from the previous security). Need to
                // think of a better way to show the error message in the
                // GUI
                PortfolioPlugin.log(e);
                trades.setInput(null);
            }
        }
        else
        {
            showSplitWarning(Optional.empty());
            trades.setInput(null);
        }
    }

    private void showSplitWarning(Optional<LegacySplitBalance> warning)
    {
        splitWarning.setText(warning.map(balance -> MessageFormat.format(Messages.MsgTradeSplitRounding,
                        balance.portfolio().getName(), Values.Date.format(balance.date()),
                        Values.Date.format(balance.splitDate()))).orElse("")); //$NON-NLS-1$
        splitWarning.setVisible(warning.isPresent());
        ((GridData) splitWarning.getLayoutData()).exclude = warning.isEmpty();
        splitWarning.getParent().layout();
    }

    @Override
    public void onRecalculationNeeded()
    {
        if (source != null)
            setInput(source);
    }
}
