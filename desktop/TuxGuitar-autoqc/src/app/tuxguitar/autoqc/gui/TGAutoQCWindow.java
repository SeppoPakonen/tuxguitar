package app.tuxguitar.autoqc.gui;

import java.io.File;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import app.tuxguitar.action.TGActionEvent;
import app.tuxguitar.action.TGActionManager;
import app.tuxguitar.action.TGActionPostExecutionEvent;
import app.tuxguitar.app.TuxGuitar;
import app.tuxguitar.app.document.TGDocument;
import app.tuxguitar.app.document.TGDocumentListManager;
import app.tuxguitar.app.system.icons.TGSkinEvent;
import app.tuxguitar.app.system.language.TGLanguageEvent;
import app.tuxguitar.app.ui.TGApplication;
import app.tuxguitar.app.util.TGFileUtils;
import app.tuxguitar.app.view.main.TGWindow;
import app.tuxguitar.app.view.util.TGDialogUtil;
import app.tuxguitar.autoqc.AutoQCReport;
import app.tuxguitar.autoqc.TGAutoQCEngine;
import app.tuxguitar.autoqc.classify.TGAutoQCClassifier.Result;
import app.tuxguitar.autoqc.classify.TGCategory;
import app.tuxguitar.autoqc.packs.TGCheckResult;
import app.tuxguitar.autoqc.richness.TGRichnessMetrics;
import app.tuxguitar.document.TGDocumentManager;
import app.tuxguitar.event.TGEvent;
import app.tuxguitar.event.TGEventListener;
import app.tuxguitar.song.models.TGSong;
import app.tuxguitar.ui.UIFactory;
import app.tuxguitar.ui.event.UIDisposeEvent;
import app.tuxguitar.ui.event.UIDisposeListener;
import app.tuxguitar.ui.event.UISelectionEvent;
import app.tuxguitar.ui.event.UISelectionListener;
import app.tuxguitar.ui.layout.UITableLayout;
import app.tuxguitar.ui.widget.UIButton;
import app.tuxguitar.ui.widget.UICheckBox;
import app.tuxguitar.ui.widget.UIDropDownSelect;
import app.tuxguitar.ui.widget.UILabel;
import app.tuxguitar.ui.widget.UIPanel;
import app.tuxguitar.ui.widget.UIReadOnlyTextBox;
import app.tuxguitar.ui.widget.UISelectItem;
import app.tuxguitar.ui.widget.UITabFolder;
import app.tuxguitar.ui.widget.UITabItem;
import app.tuxguitar.ui.widget.UITextField;
import app.tuxguitar.ui.widget.UIWindow;
import app.tuxguitar.util.TGContext;
import app.tuxguitar.util.TGSynchronizer;
import app.tuxguitar.util.configuration.TGConfigManager;

/**
 * The AutoQC inspection window opened from the Tools menu: score + grade,
 * an editable category field (curators correct misclassifications here),
 * classification rationale and the full finding list. With auto-refresh
 * enabled it re-runs mechanically 10 seconds after the last document-modifying
 * action. All engine work happens on the caller/UI threads only - the watcher
 * thread just flips flags and hops back through {@link TGSynchronizer}.
 */
public class TGAutoQCWindow implements TGEventListener {

	private static final String CONFIG_MODULE = TGAutoQCPlugin.MODULE_ID;
	private static final String KEY_AUTO_REFRESH = "autoRefresh";
	private static final long AUTO_REFRESH_DEBOUNCE_MS = 10000L;
	private static final long POLL_INTERVAL_MS = 2000L;
	/** Sentinel dropdown value enabling the free-text "other" category field. */
	private static final String CATEGORY_OTHER = "__other";

	private TGContext context;
	private TGConfigManager config;

	private UIWindow dialog;
	private UILabel scoreLabel;
	private UIDropDownSelect<String> categorySelect;
	private UITextField categoryCustomField;
	private UILabel confidenceLabel;
	private UILabel neuralLabel;
	private UILabel richnessLabel;
	private UIReadOnlyTextBox rationaleBox;
	private UIReadOnlyTextBox findingsBox;
	private UICheckBox autoRefreshCheck;
	private UIButton runButton;
	private UITabItem qualityTab;
	private UITabItem findingsTab;
	private UILabel categoryTitleLabel;
	private UILabel rationaleTitleLabel;

	private AutoQCReport lastReport;

	// touched from both threads - volatile booleans only, never widget state
	private volatile boolean autoRefreshEnabled;
	private volatile boolean documentChanged;
	private volatile long lastChangeAt;

	private final TGDocumentChangeListener changeListener = new TGDocumentChangeListener();
	private ScheduledExecutorService refreshScheduler;

	public TGAutoQCWindow(TGContext context) {
		this.context = context;
	}

	public void show() {
		final UIFactory uiFactory = TGApplication.getInstance(this.context).getFactory();
		final UIWindow uiParent = TGWindow.getInstance(this.context).getWindow();
		UITableLayout dialogLayout = new UITableLayout();

		this.dialog = uiFactory.createWindow(uiParent, false, true);
		this.dialog.setLayout(dialogLayout);
		this.dialog.addDisposeListener(new UIDisposeListener() {
			public void onDispose(UIDisposeEvent event) {
				if(TGAutoQCWindow.this.refreshScheduler != null){
					TGAutoQCWindow.this.refreshScheduler.shutdownNow();
				}
				TGActionManager.getInstance(TGAutoQCWindow.this.context).removePostExecutionListener(TGAutoQCWindow.this.changeListener);
				TuxGuitar.getInstance().getSkinManager().removeLoader( TGAutoQCWindow.this );
				TuxGuitar.getInstance().getLanguageManager().removeLoader( TGAutoQCWindow.this );
			}
		});

		//------------------HEADER--------------------------
		UITableLayout headerLayout = new UITableLayout();
		UIPanel header = uiFactory.createPanel(this.dialog, false);
		header.setLayout(headerLayout);
		dialogLayout.set(header, 1, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_CENTER, true, false);

		this.scoreLabel = uiFactory.createLabel(header);
		headerLayout.set(this.scoreLabel, 1, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_CENTER, true, false);

		this.runButton = uiFactory.createButton(header);
		this.runButton.addSelectionListener(new UISelectionListener() {
			public void onSelect(UISelectionEvent event) {
				TGAutoQCWindow.this.run();
			}
		});
		headerLayout.set(this.runButton, 1, 2, UITableLayout.ALIGN_RIGHT, UITableLayout.ALIGN_CENTER, false, false, 1, 1, 90f, null, null);
		headerLayout.set(this.runButton, UITableLayout.MARGIN_RIGHT, 0f);

		//------------------TABS--------------------------
		UITableLayout tabsLayout = new UITableLayout();
		UIPanel tabsPanel = uiFactory.createPanel(this.dialog, false);
		tabsPanel.setLayout(tabsLayout);
		dialogLayout.set(tabsPanel, 2, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_FILL, true, true, 1, 1, 680f, 400f, null);

		final UITabFolder tabFolder = uiFactory.createTabFolder(tabsPanel, false);
		tabsLayout.set(tabFolder, 1, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_FILL, true, true);

		this.qualityTab = tabFolder.createTab();
		buildQualityTab(uiFactory, this.qualityTab);
		populateCategoryItems(null);
		this.findingsTab = tabFolder.createTab();
		buildFindingsTab(uiFactory, this.findingsTab);
		tabFolder.setSelectedIndex(0);

		//------------------BOTTOM--------------------------
		UITableLayout bottomLayout = new UITableLayout();
		UIPanel bottom = uiFactory.createPanel(this.dialog, false);
		bottom.setLayout(bottomLayout);
		dialogLayout.set(bottom, 3, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_CENTER, true, false);

		this.config = new TGConfigManager(this.context, CONFIG_MODULE);
		this.autoRefreshEnabled = "true".equals(this.config.getStringValue(KEY_AUTO_REFRESH, "false"));

		this.autoRefreshCheck = uiFactory.createCheckBox(bottom);
		this.autoRefreshCheck.setSelected(this.autoRefreshEnabled);
		this.autoRefreshCheck.addSelectionListener(new UISelectionListener() {
			public void onSelect(UISelectionEvent event) {
				boolean selected = TGAutoQCWindow.this.autoRefreshCheck.isSelected();
				TGAutoQCWindow.this.autoRefreshEnabled = selected;
				TGAutoQCWindow.this.config.setValue(KEY_AUTO_REFRESH, String.valueOf(selected));
				TGAutoQCWindow.this.config.save();
				if(selected){
					// a freshly enabled watcher starts from "clean" - it must not
					// instantly re-run over pre-existing history
					TGAutoQCWindow.this.documentChanged = false;
				}
			}
		});
		bottomLayout.set(this.autoRefreshCheck, 1, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_CENTER, false, false);

		UIButton closeButton = uiFactory.createButton(bottom);
		closeButton.setDefaultButton();
		closeButton.addSelectionListener(new UISelectionListener() {
			public void onSelect(UISelectionEvent event) {
				TGAutoQCWindow.this.dialog.dispose();
			}
		});
		bottomLayout.set(closeButton, 1, 2, UITableLayout.ALIGN_RIGHT, UITableLayout.ALIGN_CENTER, false, false);
		bottomLayout.set(closeButton, UITableLayout.MARGIN_RIGHT, 0f);

		TGActionManager.getInstance(this.context).addPostExecutionListener(this.changeListener);

		this.loadIcons(false);
		this.loadProperties(false);

		TuxGuitar.getInstance().getSkinManager().addLoader( this );
		TuxGuitar.getInstance().getLanguageManager().addLoader( this );

		TGDialogUtil.openDialog(this.dialog, TGDialogUtil.OPEN_STYLE_CENTER | TGDialogUtil.OPEN_STYLE_PACK);

		this.startRefreshWatcher();

		// first paint shows results right away when a song is already open
		this.run();
	}

	// ---------------------------------------------------------------- tabs

	private void buildQualityTab(UIFactory uiFactory, UITabItem tab) {
		UITableLayout layout = new UITableLayout();
		UIPanel content = uiFactory.createPanel(tab, false);
		content.setLayout(layout);

		this.categoryTitleLabel = uiFactory.createLabel(content);
		layout.set(this.categoryTitleLabel, 1, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_CENTER, false, false);

		this.categorySelect = uiFactory.createDropDownSelect(content);
		this.categorySelect.addSelectionListener(new UISelectionListener() {
			public void onSelect(UISelectionEvent event) {
				boolean other = CATEGORY_OTHER.equals(TGAutoQCWindow.this.categorySelect.getSelectedValue());
				TGAutoQCWindow.this.categoryCustomField.setEnabled(other);
			}
		});
		layout.set(this.categorySelect, 1, 2, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_CENTER, true, false);

		// free-text field stays disabled until "other" is picked from the dropdown
		this.categoryCustomField = uiFactory.createTextField(content);
		this.categoryCustomField.setEnabled(false);
		layout.set(this.categoryCustomField, 1, 3, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_CENTER, true, false);

		this.confidenceLabel = uiFactory.createLabel(content);
		layout.set(this.confidenceLabel, 2, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_TOP, true, false, 1, 3);

		// dedicated neural-layer line: posterior, lead/suggest state, imputed features
		this.neuralLabel = uiFactory.createLabel(content);
		layout.set(this.neuralLabel, 3, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_TOP, true, false, 1, 3);

		this.richnessLabel = uiFactory.createLabel(content);
		layout.set(this.richnessLabel, 4, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_TOP, true, false, 1, 3);

		this.rationaleTitleLabel = uiFactory.createLabel(content);
		layout.set(this.rationaleTitleLabel, 5, 1, UITableLayout.ALIGN_LEFT, UITableLayout.ALIGN_TOP, false, false);

		// read-only text box wraps automatically (SWT WRAP) and scrolls vertically
		this.rationaleBox = uiFactory.createReadOnlyTextBox(content, true, false);
		layout.set(this.rationaleBox, 6, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_TOP, true, true, 1, 3);
	}

	private void populateCategoryItems(String selectedValue) {
		if(isDisposed() || this.categorySelect == null){
			return;
		}
		this.categorySelect.removeItems();
		for(TGCategory category : TGCategory.values()){
			this.categorySelect.addItem(new UISelectItem<String>(category.getLabel(), category.getLabel()));
		}
		this.categorySelect.addItem(new UISelectItem<String>(TuxGuitar.getProperty("autoqc.category.other"), CATEGORY_OTHER));
		if(selectedValue != null){
			this.categorySelect.setSelectedValue(selectedValue);
		}
	}

	private void buildFindingsTab(UIFactory uiFactory, UITabItem tab) {
		UITableLayout layout = new UITableLayout();
		UIPanel content = uiFactory.createPanel(tab, false);
		content.setLayout(layout);

		this.findingsBox = uiFactory.createReadOnlyTextBox(content, true, false);
		layout.set(this.findingsBox, 1, 1, UITableLayout.ALIGN_FILL, UITableLayout.ALIGN_FILL, true, true);
	}

	// ---------------------------------------------------------------- running

	private void run() {
		TGSong song = TGDocumentManager.getInstance(this.context).getSong();
		if(song == null){
			this.lastReport = null;
			this.renderEmpty(TuxGuitar.getProperty("autoqc.no-song"));
			return;
		}
		this.lastReport = TGAutoQCEngine.run(song, currentDocumentFilePath());
		render(this.lastReport);
	}

	private void render(AutoQCReport report) {
		Result classify = report.getClassify();

		this.scoreLabel.setText(TuxGuitar.getProperty("autoqc.score") + ": "
			+ report.getScore() + "/100 (" + report.getGrade() + ")");

		String categoryLabel = classify.category.getLabel();
		boolean knownCategory = false;
		for(TGCategory category : TGCategory.values()){
			if(category.getLabel().equals(categoryLabel)){
				knownCategory = true;
				break;
			}
		}
		if(knownCategory){
			this.populateCategoryItems(categoryLabel);
			this.categoryCustomField.setEnabled(false);
			this.categoryCustomField.setText("");
		}else{
			this.populateCategoryItems(CATEGORY_OTHER);
			this.categoryCustomField.setEnabled(true);
			this.categoryCustomField.setText(categoryLabel);
		}

		this.confidenceLabel.setText(TuxGuitar.getProperty("autoqc.confidence") + ": "
			+ Math.round(classify.confidence * 100) / 100.0
			+ "  [" + join(report.getPacks(), ", ") + "]  " + report.getDurationMs() + " ms");
		if(classify.winnerTextOnly){
			// name/path keywords alone never prove the tab's genre - keep it, mark degraded
			this.confidenceLabel.setText(this.confidenceLabel.getText()
				+ "  " + TuxGuitar.getProperty("autoqc.genre.degraded"));
		}

		this.neuralLabel.setText(neuralText(classify));

		Map<String, Double> richness = TGRichnessMetrics.dimensions(report.getView());
		this.richnessLabel.setText(TuxGuitar.getProperty("autoqc.richness") + ": "
			+ Math.round(TGRichnessMetrics.compositeIndex(richness)) + "/100"
			+ "  tiheys " + fmt(richness, TGRichnessMetrics.DIM_NOTE_DENSITY) + "/tahti"
			+ "  baarimonimuotoisuus " + fmt(richness, TGRichnessMetrics.DIM_BAR_VARIETY)
			+ "  polyfonia " + fmt(richness, TGRichnessMetrics.DIM_POLYPHONY));

		this.rationaleBox.setText(join(classify.rationale, "; "));

		StringBuilder findings = new StringBuilder();
		int fails = 0;
		int warns = 0;
		int infos = 0;
		for(TGCheckResult check : report.getChecks()){
			if(TGCheckResult.SEVERITY_FAIL.equals(check.severity)){
				fails ++;
			}else if(TGCheckResult.SEVERITY_WARN.equals(check.severity)){
				warns ++;
			}else{
				infos ++;
			}
			findings.append('[').append(check.severity.toUpperCase()).append("] ");
			// check ids already carry their pack prefix; only add it when missing
			findings.append(check.id.startsWith(check.packId) ? check.id : check.packId + "." + check.id).append(": ");
			findings.append(check.message);
			if(check.fixHint != null){
				findings.append("  -> ").append(check.fixHint);
			}
			findings.append('\n');
		}
		String header = "FAIL " + fails + " | WARN " + warns + " | INFO " + infos;
		this.findingsBox.setText(report.getChecks().isEmpty()
			? TuxGuitar.getProperty("autoqc.findings.none")
			: header + "\n\n" + findings);

		this.dialog.layout();
	}

	private void renderEmpty(String note) {
		this.scoreLabel.setText(TuxGuitar.getProperty("autoqc.not-run"));
		this.categoryCustomField.setEnabled(false);
		this.categoryCustomField.setText("");
		this.confidenceLabel.setText("");
		this.neuralLabel.setText("");
		this.richnessLabel.setText("");
		this.rationaleBox.setText("");
		this.findingsBox.setText(note);
		this.dialog.layout();
	}

	/** One-line neural-layer state: posterior, lead/suggest verdict, imputations. */
	private String neuralText(Result classify) {
		StringBuilder sb = new StringBuilder();
		sb.append(TuxGuitar.getProperty("autoqc.neural")).append(": ");
		if(!classify.neuralAvailable){
			sb.append(TuxGuitar.getProperty("autoqc.neural.unavailable"));
			if(classify.neuralLoadProblem != null){
				sb.append(" (").append(classify.neuralLoadProblem).append(')');
			}
			return sb.toString();
		}
		sb.append(classify.neuralLabel);
		sb.append(" p=").append(Math.round(classify.neuralMaxProb * 100) / 100.0);
		TGCategory rulesPick = classify.ruleCategory != null ? classify.ruleCategory : classify.category;
		if(classify.neuralLed){
			sb.append(" - ").append(TuxGuitar.getProperty("autoqc.neural.leads"));
			sb.append(" (").append(TuxGuitar.getProperty("autoqc.neural.rules"))
				.append(": ").append(rulesPick.getLabel()).append(')');
		}else{
			sb.append(" - ").append(TuxGuitar.getProperty("autoqc.neural.suggests"));
			sb.append(" (").append(rulesPick.getLabel()).append(')');
		}
		if(classify.neuralFilled != null && classify.neuralFilled.length() > 0){
			sb.append("  [").append(TuxGuitar.getProperty("autoqc.neural.filled"))
				.append(": ").append(classify.neuralFilled).append(']');
		}
		return sb.toString();
	}

	// ---------------------------------------------------------------- auto refresh

	private void startRefreshWatcher() {
		ThreadFactory daemon = new ThreadFactory() {
			public Thread newThread(Runnable runnable) {
				Thread thread = new Thread(runnable, "tuxguitar-autoqc-refresh");
				thread.setDaemon(true);
				return thread;
			}
		};
		this.refreshScheduler = Executors.newSingleThreadScheduledExecutor(daemon);
		this.refreshScheduler.scheduleWithFixedDelay(new Runnable() {
			public void run() {
				pollForAutoRefresh();
			}
		}, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
	}

	private void pollForAutoRefresh() {
		if(isDisposed() || !this.autoRefreshEnabled || !this.documentChanged){
			return;
		}
		if(System.currentTimeMillis() - this.lastChangeAt < AUTO_REFRESH_DEBOUNCE_MS){
			return;
		}
		this.documentChanged = false;
		final TGContext windowContext = this.context;
		TGSynchronizer.getInstance(windowContext).executeLater(new Runnable() {
			public void run() {
				if(!isDisposed()){
					run();
				}
			}
		});
	}

	/**
	 * Fires after every executed action; the shared document-modifier list tells
	 * us which of them actually changed the song, giving exact change detection
	 * without walking the model.
	 */
	private class TGDocumentChangeListener implements TGEventListener {
		public void processEvent(TGEvent event) {
			if(!TGActionPostExecutionEvent.EVENT_TYPE.equals(event.getEventType())){
				return;
			}
			Object actionId = event.getAttribute(TGActionEvent.ATTRIBUTE_ACTION_ID);
			if(actionId instanceof String
				&& app.tuxguitar.app.action.TGActionAdapterManager.getInstance(TGAutoQCWindow.this.context)
					.getDocumentModifierListener().containsActionId((String) actionId)) {
				TGAutoQCWindow.this.documentChanged = true;
				TGAutoQCWindow.this.lastChangeAt = System.currentTimeMillis();
			}
		}
	}

	// ---------------------------------------------------------------- helpers

	private static String fmt(Map<String, Double> dims, String key) {
		Double value = dims.get(key);
		if(value == null){
			return "-";
		}
		return String.valueOf(Math.round(value.doubleValue() * 100) / 100.0);
	}

	private static String join(Iterable<?> values, String separator) {
		StringBuilder joined = new StringBuilder();
		for(Object value : values){
			if(joined.length() > 0){
				joined.append(separator);
			}
			joined.append(value);
		}
		return joined.toString();
	}

	/** Mirrors the MCP tool's provenance lookup: bound local file path, if any. */
	private String currentDocumentFilePath() {
		TGDocument document = TGDocumentListManager.getInstance(this.context).findCurrentDocument();
		if(document == null){
			return null;
		}
		URI uri = document.getUri();
		if(uri == null || uri.isOpaque() || !TGFileUtils.isLocalFile(uri)){
			return null;
		}
		return new File(uri).getAbsolutePath();
	}

	public boolean isDisposed() {
		return this.dialog == null || this.dialog.isDisposed();
	}

	public void loadProperties() {
		this.loadProperties(true);
	}

	public void loadProperties(boolean layout) {
		if(!isDisposed()){
			this.dialog.setText(TuxGuitar.getProperty("autoqc.window"));
			this.qualityTab.setText(TuxGuitar.getProperty("autoqc.tab.quality"));
			this.findingsTab.setText(TuxGuitar.getProperty("autoqc.tab.findings"));
			this.runButton.setText(TuxGuitar.getProperty("autoqc.run.button"));
			this.categoryTitleLabel.setText(TuxGuitar.getProperty("autoqc.category"));
			this.rationaleTitleLabel.setText(TuxGuitar.getProperty("autoqc.rationale"));
			String selectedCategory = this.categorySelect != null ? this.categorySelect.getSelectedValue() : null;
			this.populateCategoryItems(selectedCategory);
			this.autoRefreshCheck.setText(TuxGuitar.getProperty("autoqc.auto-refresh"));
			if(this.lastReport != null){
				// language changed - rebuild every dynamic line incl. the neural panel
				this.render(this.lastReport);
				return;
			}
			if(layout){
				this.dialog.layout();
			}
		}
	}

	public void loadIcons() {
		this.loadIcons(true);
	}

	public void loadIcons(boolean layout) {
		if(!isDisposed()){
			this.dialog.setImage(TuxGuitar.getInstance().getIconManager().getAppIcon());
			if(layout){
				this.dialog.layout();
			}
		}
	}

	public void processEvent(TGEvent event) {
		if( TGSkinEvent.EVENT_TYPE.equals(event.getEventType()) ) {
			this.loadIcons();
		}
		else if( TGLanguageEvent.EVENT_TYPE.equals(event.getEventType()) ) {
			this.loadProperties();
		}
	}
}