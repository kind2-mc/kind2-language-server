package edu.uiowa.kind2.lsp;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.ConfigurationItem;
import org.eclipse.lsp4j.ConfigurationParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeConfigurationCapabilities;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.InitializeError;
import org.eclipse.lsp4j.InitializeErrorCode;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializeResult;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.SaveOptions;
import org.eclipse.lsp4j.ServerCapabilities;
import org.eclipse.lsp4j.SetTraceParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.TextDocumentSyncKind;
import org.eclipse.lsp4j.TextDocumentSyncOptions;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.jsonrpc.CompletableFutures;
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError;
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode;
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import edu.uiowa.cs.clc.kind2.Kind2Exception;
import edu.uiowa.cs.clc.kind2.api.IProgressMonitor;
import edu.uiowa.cs.clc.kind2.api.ITPSolverOption;
import edu.uiowa.cs.clc.kind2.api.IVCCategory;
import edu.uiowa.cs.clc.kind2.api.Kind2Api;
import edu.uiowa.cs.clc.kind2.api.LogLevel;
import edu.uiowa.cs.clc.kind2.api.MCSCategory;
import edu.uiowa.cs.clc.kind2.api.Module;
import edu.uiowa.cs.clc.kind2.api.QESolverOption;
import edu.uiowa.cs.clc.kind2.api.ResultListener;
import edu.uiowa.cs.clc.kind2.api.SolverOption;
import edu.uiowa.cs.clc.kind2.results.Analysis;
import edu.uiowa.cs.clc.kind2.results.AstInfo;
import edu.uiowa.cs.clc.kind2.results.ConstDeclInfo;
import edu.uiowa.cs.clc.kind2.results.ContractInfo;
import edu.uiowa.cs.clc.kind2.results.FunctionInfo;
import edu.uiowa.cs.clc.kind2.results.LemmaInfo;
import edu.uiowa.cs.clc.kind2.results.Log;
import edu.uiowa.cs.clc.kind2.results.NodeInfo;
import edu.uiowa.cs.clc.kind2.results.NodeResult;
import edu.uiowa.cs.clc.kind2.results.Property;
import edu.uiowa.cs.clc.kind2.results.RealizabilityResult;
import edu.uiowa.cs.clc.kind2.results.Result;
import edu.uiowa.cs.clc.kind2.results.TypeDeclInfo;

/**
 * LanguageServer
 */
public class Kind2LanguageServer
    implements org.eclipse.lsp4j.services.LanguageServer, LanguageClientAware {

  // The version of the protocol between the Kind 2 extension and this server. See "Protocol
  // versions" in the README before changing either value.
  // 2: the kind2.parse_on_save setting, and the version in kind2/updateComponents.
  static final int PROTOCOL_VERSION = 2;
  // The oldest protocol version this server still supports.
  static final int MIN_PROTOCOL_VERSION = 1;
  // Clients from before the version check send no version, and use protocol version 1.
  private static final int UNVERSIONED_PROTOCOL_VERSION = 1;
  static final String PROTOCOL_VERSION_OPTION = "kind2ProtocolVersion";

  private static final String SAFE_MODE_ENV = "KIND2_SAFE_MODE";
  private static final String SAFE_MODE_CPU_USAGE_ENV_VAR = "KIND2_SAFE_MODE_CPU";
  private static final String SAFE_MODE_MEMORY_USAGE_ENV_VAR = "KIND2_SAFE_MODE_MEMORY";
  private static final String SAFE_MODE_ENV_SWAP_USAGE_ENV_VAR = "KIND2_SAFE_MODE_SWAP";

  // The least time between parses of an edited document, and how long a burst
  // of edits must pause before its final text is parsed.
  private static final long PARSE_THROTTLE_MS = 300;
  // How long a request that reads parse results waits for the latest parse.
  private static final long PARSE_WAIT_SECONDS = 5;
  // The same, in safe mode, where each parse also starts a container.
  private static final long SAFE_MODE_PARSE_WAIT_SECONDS = 20;
  // How long shutdown waits for running parses to stop.
  private static final long SHUTDOWN_WAIT_SECONDS = 10;

  private Kind2LanguageClient client;
  private Map<String, String> openDocuments;
  private Map<String, Result> parseResults;
  private Map<String, Map<String, NodeResult>> analysisResults;
  private final boolean safeMode;

  /**
   * The latest version of each open document. Each open or change of a
   * document gets a new version object, so a version is never reused, even
   * after a document is closed and reopened. A parse is out of date, and is
   * cancelled, as soon as its version is no longer the document's latest one.
   */
  private final Map<String, DocumentVersion> documentVersions;
  /**
   * Held while a parse makes its last version check and publishes its results,
   * and while a document is closed, so parses publish in version order and
   * none can publish after a close. A new version doesn't take it: a parse
   * that publishes just after an edit is replaced by the next one.
   * Analyses (check, realizability, minimal cut sets) also publish their
   * diagnostics under it, and only while the version they ran on is the latest.
   */
  private final Object publishLock = new Object();
  private final ScheduledExecutorService parseScheduler;
  /**
   * Runs the parses themselves, which block on Kind 2, so they never wait for
   * (or hold up) other work on the common pool. Out-of-date parses are
   * cancelled, so there are about as many threads as documents being parsed.
   */
  private final ExecutorService parseExecutor;
  /**
   * The client's {@code kind2.parse_on_save} setting: whether documents are
   * parsed only when saved. Read once the client is initialized and again on
   * each configuration change it reports, so deciding whether to parse never
   * waits for the client. False until the client first answers.
   */
  private volatile boolean parseOnSave;
  /**
   * Whether the client lets the server ask to be told of configuration
   * changes, which clients such as VS Code only report to a server that asks.
   */
  private volatile boolean canWatchConfiguration;

  /** One version of an open document. */
  private static final class DocumentVersion {
    /**
     * The client's number for this version (from didOpen or didChange), sent
     * back with {@code kind2/updateComponents} so the client can tell whether
     * the components match its text. Null if the client sent none.
     */
    final Integer clientVersion;

    DocumentVersion(Integer clientVersion) {
      this.clientVersion = clientVersion;
    }

    /**
     * Completes once this version has been parsed, or once it never will be
     * (a newer version, a close, or shutdown).
     */
    final CompletableFuture<Void> settled = new CompletableFuture<>();
    /**
     * Completes once the latest save's parse of this version has run or been
     * skipped, or once it never will (as for {@link #settled}). Complete until
     * the version is saved. Replaced on the thread that reads client messages.
     */
    volatile CompletableFuture<Void> saved = CompletableFuture.completedFuture(null);
    /**
     * Set once a save's parse of this version starts (not when a save is
     * skipped). It makes the version's open or edit parse out of date: the
     * save's parse replaces it, and may read newer included files.
     */
    volatile boolean saveParseStarted;
    /**
     * Set, under {@code publishLock}, once a parse of this version has
     * published its results, whose positions then match this version's text.
     */
    volatile boolean parsed;
    /**
     * The throttle timer that will parse this version, if any. Set and
     * cancelled in order on the thread that reads client messages.
     */
    volatile ScheduledFuture<?> pendingParse;
    /** When a parse of this version started ({@link System#nanoTime()}), or 0. */
    volatile long parseStarted;

    /** Whether a parse of this version is waiting or started recently. */
    boolean parsePendingOrRecent() {
      ScheduledFuture<?> pending = pendingParse;
      return (pending != null && !pending.isDone())
          || (parseStarted != 0 && System.nanoTime() - parseStarted
              < TimeUnit.MILLISECONDS.toNanos(PARSE_THROTTLE_MS));
    }

    void cancelPendingParse() {
      ScheduledFuture<?> pending = pendingParse;
      if (pending != null) {
        pending.cancel(false);
      }
    }

    /** Ends every wait on this version, which will never be parsed now. */
    void release() {
      settled.complete(null);
      saved.complete(null);
    }
  }

  public Kind2LanguageServer() {
    client = null;
    openDocuments = new ConcurrentHashMap<>();
    parseResults = new ConcurrentHashMap<>();
    analysisResults = new ConcurrentHashMap<>();
    documentVersions = new ConcurrentHashMap<>();
    AtomicInteger parseThreads = new AtomicInteger();
    parseExecutor = Executors.newCachedThreadPool(runnable -> {
      Thread thread = new Thread(runnable, "kind2-parse-" + parseThreads.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    });
    ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
      Thread thread = new Thread(runnable, "kind2-parse-scheduler");
      thread.setDaemon(true);
      return thread;
    });
    // Drop cancelled timers (and the text they hold) right away, rather than
    // when their delay would have run out.
    scheduler.setRemoveOnCancelPolicy(true);
    parseScheduler = scheduler;
    safeMode = safeModeIsEnabled();
    Result.setOpeningSymbols("");
    Result.setClosingSymbols("");
  }
  private static Double getSafeModeCpuUsage(){
    String value = System.getenv(SAFE_MODE_CPU_USAGE_ENV_VAR);
    if (value == null || value.trim().isEmpty()){
      return null;
    }
    try{
      return Double.valueOf(Double.parseDouble(value));
    } catch (NumberFormatException e){
      throw new IllegalArgumentException(SAFE_MODE_CPU_USAGE_ENV_VAR + " was set to " + value + ", but a floating point-value was expected (e.g. 1.5)");
    }
  }

  private static String getMemoryAmount(String env_var){
    String value = System.getenv(env_var);
    if (value == null || value.trim().isEmpty()){
      return null;
    }    
    return value;
  }

  private static String getSafeModeMemoryUsage(){
    return getMemoryAmount(SAFE_MODE_MEMORY_USAGE_ENV_VAR);
  }

  private static String getSafeModeSwapUsage(){
    return getMemoryAmount(SAFE_MODE_ENV_SWAP_USAGE_ENV_VAR);
  }
  private static boolean safeModeIsEnabled() {
    String value = System.getenv(SAFE_MODE_ENV);
    if (value == null) {
      return false;
    }

    switch (value.trim().toLowerCase()) {
    case "true":
      return true;
    case "false":
      return false;
    default:
      throw new IllegalArgumentException("Safe mode variable initialized with " + value + " but expected 'true' or 'false'.");
    }
  }


  private String getRequiredEnv(String name) {
    String value = System.getenv(name);
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    return value;
  }

  private boolean applyServerConfiguredSolverPaths(Kind2Api api) {
    String bitwuzlaBin = getRequiredEnv("KIND2_BITWUZLA_BIN");
    String cvc5Bin = getRequiredEnv("KIND2_CVC5_BIN");
    String mathsatBin = getRequiredEnv("KIND2_MATHSAT_BIN");
    String opensmtBin = getRequiredEnv("KIND2_OPENSMT_BIN");
    String smtInterpolJar = getRequiredEnv("KIND2_SMTINTERPOL_JAR");
    String yicesBin = getRequiredEnv("KIND2_YICES_BIN");
    String yices2Bin = getRequiredEnv("KIND2_YICES2_BIN");
    String z3Bin = getRequiredEnv("KIND2_Z3_BIN");

    if (bitwuzlaBin == null
        && cvc5Bin == null && mathsatBin == null
        && opensmtBin == null && smtInterpolJar == null && yicesBin == null
        && yices2Bin == null && z3Bin == null) {
      client.showMessage(new MessageParams(MessageType.Error,
          "Safe mode is enabled, but no solver paths are available from the environment."));
      return false;
    }

    if (bitwuzlaBin != null) {
      api.setBitwuzlaBin(bitwuzlaBin);
    }
    if (cvc5Bin != null) {
      api.setcvc5Bin(cvc5Bin);
    }
    if (mathsatBin != null) {
      api.setMathSATBin(mathsatBin);
    }
    if (opensmtBin != null) {
      api.setOpenSMTBin(opensmtBin);
    }
    if (smtInterpolJar != null) {
      api.setSmtInterpolJar(smtInterpolJar);
    }
    if (yicesBin != null) {
      api.setYicesBin(yicesBin);
    }
    if (yices2Bin != null) {
      api.setYices2Bin(yices2Bin);
    }
    if (z3Bin != null) {
      api.setZ3Bin(z3Bin);
    }
    return true;
  }

  public String getText(String uri) throws IOException, URISyntaxException {
    if (openDocuments.containsKey(uri)) {
      return openDocuments.get(uri);
    }
    throw new IOException("File not open: " + uri);
  }

  /**
   * Normalizes a client-supplied uri so the same file always maps to the
   * same string, regardless of whether the client has percent-encoded characters
   * such as the Windows drive letter colon (file:///c%3A/... vs file:///c:/...).
   */
  private String normalizeUri(String uri) {
    if (uri == null) {
      return null;
    }
    try {
      URI parsed = new URI(uri);
      if ("file".equalsIgnoreCase(parsed.getScheme())) {
        return Paths.get(parsed).toUri().toString();
      }
      return parsed.normalize().toString();
    } catch (URISyntaxException | IllegalArgumentException e) {
      return uri;
    }
  }

  private void configureIncludeContext(Kind2Api api, String uri)
      throws URISyntaxException {
    URI documentUri = new URI(uri);
    if (!"file".equalsIgnoreCase(documentUri.getScheme())) {
      return;
    }

    Path documentPath = Paths.get(documentUri);
    Path parent = documentPath.getParent();
    if (parent != null) {
      api.includeDir(pathToKind2(parent));
    }
    api.setFakeFilepath(pathToKind2(documentPath));
  }

  /**
   * Kind2 embeds this path verbatim (unescaped) in its JSON output, so
   * backslashes from Windows-native paths would corrupt the JSON stream.
   * On other platforms a backslash is a legal file name character, so the
   * path is left untouched.
   */
  String pathToKind2(Path path) {
    if (System.getProperty("os.name").startsWith("Windows")) {
      return path.toString().replace('\\', '/');
    }
    return path.toString();
  }

  void checkLog(Result result) throws ResponseErrorException {
    for (Log log : result.getKind2Logs()) {
      if (log.getLevel() == edu.uiowa.cs.clc.kind2.results.LogLevel.fatal
          || log.getLevel() == edu.uiowa.cs.clc.kind2.results.LogLevel.error) {
        throw new ResponseErrorException(
            new ResponseError(ResponseErrorCode.InternalError,
                "An error occurred while checking the component:\n"
                    + log.getValue(),
                null));
      }
    }
  }

  Diagnostic logToDiagnostic(Log log) {
    DiagnosticSeverity ds;
    switch (log.getLevel()) {
    case off:
    case fatal:
    case error:
      ds = DiagnosticSeverity.Error;
      break;
    case warn:
      ds = DiagnosticSeverity.Warning;
      break;
    case note:
    case info:
    case debug:
    case trace:
      ds = DiagnosticSeverity.Information;
      break;
    default:
      ds = null;
      break;
    }

    if (ds == null) {
      return null;
    }

    if (log.getLine() != null) {
      return new Diagnostic(
          new Range(
              new Position(Integer.parseInt(log.getLine()) - 1,
                  Integer.parseInt(log.getColumn()) - 1),
              new Position(Integer.parseInt(log.getLine()), 0)),
          log.getValue(), ds, "Kind 2: " + log.getSource());
    }
    return new Diagnostic(new Range(new Position(0, 0), new Position(0, 0)),
        log.getValue(), ds, "Kind 2: " + log.getSource());
  }
  
  /**
   * Gives a document a new version, which makes any parse of an older version
   * out of date, and cancels its pending parse, if any.
   *
   * @param clientVersion the client's number for the new version, or null
   * @return the new version
   */
  private DocumentVersion newDocumentVersion(String uri, Integer clientVersion) {
    DocumentVersion version = new DocumentVersion(clientVersion);
    DocumentVersion previous = documentVersions.put(uri, version);
    if (previous != null) {
      previous.cancelPendingParse();
      previous.release();
    }
    return version;
  }

  /**
   * Closes a document: makes any parse of it out of date, cancels its pending
   * parse, if any, and clears its results and diagnostics.
   */
  private void closeDocument(String uri) {
    synchronized (publishLock) {
      DocumentVersion previous = documentVersions.remove(uri);
      if (previous != null) {
        previous.cancelPendingParse();
        previous.release();
      }
      parseResults.remove(uri);
      client.publishDiagnostics(
          new PublishDiagnosticsParams(uri, new ArrayList<>()));
    }
  }

  private boolean isLatestVersion(String uri, DocumentVersion version) {
    // After shutdown, every parse is out of date.
    return !parseExecutor.isShutdown() && documentVersions.get(uri) == version;
  }

  /**
   * Publishes an analysis's diagnostics, unless the document has changed or
   * been closed since the analysis started on {@code version}.
   */
  private void publishAnalysisDiagnostics(String uri, DocumentVersion version,
      List<Diagnostic> diagnostics) {
    synchronized (publishLock) {
      if (version != null && isLatestVersion(uri, version)) {
        client.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnostics));
      }
    }
  }

  /**
   * Completes once the latest version of a document has been parsed, or won't
   * be: its parse was skipped (with {@code kind2.parse_on_save}, an edit is
   * only parsed once saved) or failed. Gives up after
   * {@link #PARSE_WAIT_SECONDS} ({@link #SAFE_MODE_PARSE_WAIT_SECONDS} in safe
   * mode). So the parse results can still be an older version's, with
   * positions in older text: see {@link #latestParseResults}.
   */
  private CompletableFuture<Void> whenParsed(String uri) {
    CompletableFuture<Void> parsed = latestVersionParsed(uri);
    try {
      ScheduledFuture<?> timeout = parseScheduler.schedule(
          () -> parsed.complete(null),
          safeMode ? SAFE_MODE_PARSE_WAIT_SECONDS : PARSE_WAIT_SECONDS,
          TimeUnit.SECONDS);
      parsed.whenComplete((ignored, ex) -> timeout.cancel(false));
    } catch (RejectedExecutionException e) {
      // The server has been shut down, so there is nothing left to wait for.
      parsed.complete(null);
    }
    return parsed;
  }

  private CompletableFuture<Void> latestVersionParsed(String uri) {
    DocumentVersion latest = documentVersions.get(uri);
    if (latest == null) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> saved = latest.saved;
    // Wait for the version's open or edit parse and for its latest save's
    // parse. If a newer version or save took over meanwhile, wait for that.
    return CompletableFuture.allOf(latest.settled, saved)
        .thenCompose(ignored ->
            documentVersions.get(uri) == latest && latest.saved == saved
                ? CompletableFuture.completedFuture(null)
                : latestVersionParsed(uri));
  }

  /**
   * A document's parse results if they are its latest version's, so their
   * positions match the text the client has; otherwise null, as for an edit
   * not yet saved with {@code kind2.parse_on_save}.
   */
  private Result latestParseResults(String uri) {
    synchronized (publishLock) {
      DocumentVersion latest = documentVersions.get(uri);
      return latest != null && latest.parsed ? parseResults.get(uri) : null;
    }
  }

  /** What led to a parse, which decides whether {@code kind2.parse_on_save} skips it. */
  private enum ParseTrigger {
    /** The document was opened: always parsed. */
    OPEN,
    /** The document was edited: skipped if the client only wants parses on save. */
    EDIT,
    /** The document was saved: parsed only if the client only wants parses on save. */
    SAVE
  }

  /**
   * Parses a version of a document in the background, then tells the client to
   * update its components if the parse was not out of date.
   */
  private void startParse(String uri, DocumentVersion version, String text) {
    startParse(uri, version, text, ParseTrigger.OPEN);
  }

  /**
   * Same as {@link #startParse(String, DocumentVersion, String)}, but nothing is
   * parsed if {@code trigger} doesn't call for a parse under the client's
   * {@code kind2.parse_on_save} setting. Either way, an open or edit parse
   * completes the version's {@code settled} and a save parse its
   * {@code saved}, so requests that wait for a parse are not held up by one
   * that is skipped. Each releases only its own wait: a skipped edit must not
   * end the wait for a save's parse, nor a skipped save the wait for an edit's.
   */
  private void startParse(String uri, DocumentVersion version, String text,
      ParseTrigger trigger) {
    CompletableFuture<Void> done =
        trigger == ParseTrigger.SAVE ? version.saved : version.settled;
    if (trigger != ParseTrigger.OPEN
        && parseOnSave != (trigger == ParseTrigger.SAVE)) {
      done.complete(null);
      return;
    }
    if (trigger == ParseTrigger.SAVE) {
      version.saveParseStarted = true;
    } else {
      version.parseStarted = System.nanoTime();
    }
    // Beyond a newer version, a later parse of the same version, which may read
    // newer included files, replaces this one: a save's parse is out of date
    // once the version is saved again, an open or edit parse once a save's
    // parse starts.
    BooleanSupplier current = trigger == ParseTrigger.SAVE
        ? () -> isLatestVersion(uri, version) && version.saved == done
        : () -> isLatestVersion(uri, version) && !version.saveParseStarted;
    try {
      CompletableFuture.runAsync(() -> parse(uri, version, current, text),
          parseExecutor)
      .exceptionally(ex -> {
          client.showMessage(getFatalErrorMessage(ex));
          return null;
      })
      .whenComplete((ignored, ex) -> done.complete(null));
    } catch (RejectedExecutionException e) {
      // The server has been shut down, so there is nothing to parse for.
      done.complete(null);
    }
  }

  /**
   * Reads the client's {@code kind2.parse_on_save} setting into
   * {@link #parseOnSave}, without waiting for the answer. False if the client
   * doesn't say; unchanged if it can't answer.
   */
  private void readSettings() {
    ConfigurationItem kind2Options = new ConfigurationItem();
    kind2Options.setSection("kind2");
    client.configuration(new ConfigurationParams(Arrays.asList(kind2Options)))
        .thenAccept(configs -> {
          JsonElement value = ((JsonObject) configs.get(0)).get("parse_on_save");
          parseOnSave = value != null && !value.isJsonNull() && value.getAsBoolean();
        })
        .exceptionally(ex -> {
          // A missing or malformed kind2 section, or a client that can't answer.
          return null;
        });
  }

  /**
   * Parses a version of a document once it has gone {@link #PARSE_THROTTLE_MS}
   * without edits (unless the client only wants parses on save). A newer edit
   * cancels this parse before it starts.
   */
  private void scheduleParse(String uri, DocumentVersion version, String text) {
    // The timer only hands the parse off, so a long parse of one document
    // never delays the timers of the others.
    try {
      version.pendingParse = parseScheduler.schedule(
          () -> startParse(uri, version, text, ParseTrigger.EDIT),
          PARSE_THROTTLE_MS, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // The server has been shut down, so there is nothing to parse for.
      version.settled.complete(null);
    }
  }

  /**
   * Builds a progress monitor that only reports cancellation.
   */
  private static IProgressMonitor monitorFrom(BooleanSupplier isCanceled) {
    return new IProgressMonitor() {
      @Override
      public boolean isCanceled() {
        return isCanceled.getAsBoolean();
      }

      @Override
      public void done() {
      }
    };
  }

  /**
   * Call Kind 2 to parse a lustre file and check for syntax errors.
   *
   * The run is cancelled as soon as it is out of date, and its results are
   * then dropped. Otherwise its results (or their removal, if it fails) are
   * published and the client is told to update its components, both under
   * {@link #publishLock}, so the client hears of parses in publish order.
   *
   * @param uri the uri of the lustre file to parse.
   * @param version the version of the document that {@code text} belongs to.
   * @param current whether the run is still up to date: false once the
   *        document has a newer version, or a later parse of the same version
   *        replaces it (see {@code startParse}).
   * @param text the text of the document to parse.
   */
  void parse(String uri, DocumentVersion version, BooleanSupplier current,
      String text) {
    Integer clientVersion = version.clientVersion;
    if (!current.getAsBoolean()) {
      return;
    }
    client.logMessage(new MessageParams(MessageType.Info, "parsing..."));

    IProgressMonitor monitor = monitorFrom(() -> !current.getAsBoolean());
    Result result = new Result();

    // ignore exceptions from syntax errors
    try {
      Kind2Api api = getPresetKind2Api();
      if (api == null) {
        // No usable Kind 2 (the user was already told why). As when a parse
        // fails, drop the older version's results, which no longer match the
        // text, and still have the client update its components.
        synchronized (publishLock) {
          if (!current.getAsBoolean()) {
            return;
          }
          parseResults.remove(uri);
          client.publishDiagnostics(new PublishDiagnosticsParams(uri, new ArrayList<>()));
          client.updateComponents(uri, clientVersion);
        }
        return;
      }
      configureIncludeContext(api, uri);
      api.setOnlyParse(true);
      api.setLsp(true);
      api.execute(text, result, monitor);
    } catch (URISyntaxException | InterruptedException | ExecutionException
      | RuntimeException e) {
      // Any failure (Kind2Exception and IllegalArgumentException included, as
      // well as unexpected ones) is only reported for the latest version.
      synchronized (publishLock) {
        if (!current.getAsBoolean()) {
          return;
        }
        // The results of an older version no longer match the text, so don't
        // keep serving them (or their diagnostics) after this parse failed.
        parseResults.remove(uri);
        client.publishDiagnostics(new PublishDiagnosticsParams(uri, new ArrayList<>()));
        // The client still shows the old components, so have it update them.
        client.updateComponents(uri, clientVersion);
      }
      client.showMessage(getFatalErrorMessage(e));
      return;
    }

    List<Diagnostic> diagnostics = new ArrayList<>();

    for (Log log : result.getAllKind2Logs()) {
      Diagnostic diagnostic = logToDiagnostic(log);
      if (diagnostic != null) {
        diagnostics.add(diagnostic);
      }
    }

    synchronized (publishLock) {
      // A cancelled run returns normally with partial results, so check again.
      if (!current.getAsBoolean()) {
        client.logMessage(new MessageParams(MessageType.Info,
            "parsing cancelled: a newer parse replaces it."));
        return;
      }
      parseResults.put(uri, result);
      version.parsed = true;
      client.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnostics));
      client.updateComponents(uri, clientVersion);
    }
    client.logMessage(new MessageParams(MessageType.Info, "parsing done."));
  }

  @Override
  public CompletableFuture<InitializeResult> initialize(
      InitializeParams params) {
    ResponseError versionError =
        checkProtocolVersion(params.getInitializationOptions());
    if (versionError != null) {
      CompletableFuture<InitializeResult> rejected = new CompletableFuture<>();
      rejected.completeExceptionally(new ResponseErrorException(versionError));
      return rejected;
    }
    WorkspaceClientCapabilities workspace = params.getCapabilities() == null
        ? null : params.getCapabilities().getWorkspace();
    DidChangeConfigurationCapabilities configuration = workspace == null
        ? null : workspace.getDidChangeConfiguration();
    canWatchConfiguration = configuration != null
        && Boolean.TRUE.equals(configuration.getDynamicRegistration());
    return CompletableFuture.supplyAsync(() -> {
      client.logMessage(
          new MessageParams(MessageType.Info, "Initializing server..."));
      ServerCapabilities sCapabilities = new ServerCapabilities();
      TextDocumentSyncOptions syncOptions = new TextDocumentSyncOptions();
      syncOptions.setOpenClose(true);
      syncOptions.setChange(TextDocumentSyncKind.Full);
      syncOptions.setSave(new SaveOptions(true));
      sCapabilities.setTextDocumentSync(syncOptions);
      sCapabilities.setDocumentSymbolProvider(true);
      sCapabilities.setDefinitionProvider(true);
      JsonObject experimental = new JsonObject();
      experimental.addProperty(PROTOCOL_VERSION_OPTION, PROTOCOL_VERSION);
      sCapabilities.setExperimental(experimental);
      return new InitializeResult(sCapabilities);
    });
  }

  /**
   * Returns the error to reject initialization with if the client's protocol version, sent in
   * its initialization options, is not one this server supports, or null if it is.
   * <p>
   * A rejected client is expected to stop, as vscode-languageclient does. The server doesn't
   * enforce that: the check helps compatible clients report a mismatch, and isn't a security
   * boundary, since any client can claim a supported version.
   */
  static ResponseError checkProtocolVersion(Object initializationOptions) {
    double version = UNVERSIONED_PROTOCOL_VERSION;
    String versionText = String.valueOf(UNVERSIONED_PROTOCOL_VERSION);
    JsonElement value = initializationOptions instanceof JsonObject
        ? ((JsonObject) initializationOptions).get(PROTOCOL_VERSION_OPTION)
        : null;
    if (value != null && !value.isJsonNull()) {
      if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
        return invalidProtocolVersion(value);
      }
      // Compare as a double, since narrowing to an int would wrap out-of-range values around.
      version = value.getAsDouble();
      if (Double.isInfinite(version) || version != Math.floor(version)) {
        return invalidProtocolVersion(value);
      }
      versionText = value.getAsString();
    }

    String versions = " (The extension uses protocol version " + versionText
        + ", and the server supports versions " + MIN_PROTOCOL_VERSION + " to "
        + PROTOCOL_VERSION + ".)";
    if (version < MIN_PROTOCOL_VERSION) {
      return protocolVersionError("This version of the Kind 2 extension is no "
          + "longer supported by the Kind 2 server. Please update the extension."
          + versions);
    }
    if (version > PROTOCOL_VERSION) {
      return protocolVersionError("This version of the Kind 2 extension needs a "
          + "newer Kind 2 server than the one it connected to." + versions);
    }
    return null;
  }

  private static ResponseError invalidProtocolVersion(JsonElement value) {
    return protocolVersionError(
        "The Kind 2 extension sent an invalid protocol version: " + value + ".");
  }

  private static ResponseError protocolVersionError(String message) {
    return new ResponseError(InitializeErrorCode.unknownProtocolVersion,
        message, new InitializeError(false));
  }

  @Override
  public void initialized(InitializedParams params) {
    client
        .logMessage(new MessageParams(MessageType.Info, "Server initialized."));
    if (canWatchConfiguration) {
      // Be told when the kind2 settings change, to read them again.
      JsonObject options = new JsonObject();
      options.addProperty("section", "kind2");
      client.registerCapability(new RegistrationParams(Arrays.asList(
          new Registration("kind2-configuration",
              "workspace/didChangeConfiguration", options))));
    }
    readSettings();
  }


  @Override
  public void setTrace(SetTraceParams params) {
    // Trace negotiation is optional for this server. Ignore it to avoid
    // throwing UnsupportedOperationException from the default interface method.
  }
  Path pathFromKind2(String path) {
      if (System.getProperty("os.name").startsWith("Windows")
          && path.matches("^/[A-Za-z]:/.*")) {
        return Paths.get(path.substring(1));
      }
      return Paths.get(path);
    }
  private String replacePathWithUri(String json, String mainUri, String path)
      throws URISyntaxException {   
    JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
    URI base = new URI(mainUri);
    URI resolved;

    if (path == null || path.trim().isEmpty()) {
      resolved = base;
    } else {
      URI candidate;
      try {
        candidate = new URI(path);
      } catch (URISyntaxException e) {
        candidate = null;
      }

      if (candidate != null && candidate.isAbsolute()
          && candidate.getScheme() != null
          // Reject windows drive letter as URI scheme
          && candidate.getScheme().length() > 1) {
        resolved = candidate;
      } else if ("file".equalsIgnoreCase(base.getScheme())) {
        try {
          Path p = pathFromKind2(path);
          resolved = (p.isAbsolute() ? p : Paths.get(base).resolveSibling(path)).toUri();
        } catch (IllegalArgumentException e) {
          // Covers InvalidPathException for characters the platform disallows.
          throw new URISyntaxException(path, "This path is not a valid file path");
        }
      } else {
        try {
          resolved = base.resolve(path);
        } catch (IllegalArgumentException e) {
          throw new URISyntaxException(path, "This path is not a valid URI");
        }
      }
    }

    URI normalized = resolved.normalize();
    if ("file".equalsIgnoreCase(normalized.getScheme())) {
      normalized = new URI(normalized.getScheme(), "", normalized.getPath(),
          normalized.getQuery(), normalized.getFragment());
    }

    // toASCIIString so non-ASCII names are percent-encoded the way clients
    // spell them (VS Code's Uri.toString()).
    obj.addProperty("file", normalized.toASCIIString());
    return obj.toString();
  }

  /**
   * @return the components
   */
  @JsonRequest(value = "kind2/getComponents", useSegment = false)
  public CompletableFuture<List<String>> getComponents(JsonElement params) {
    client.logMessage(new MessageParams(MessageType.Info, "Getting components..."));
    return CompletableFuture.supplyAsync(() -> {
      String uri = normalizeUri(extractSingleStringParam(params, "kind2/getComponents"));

      if (uri == null) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InvalidParams, "Expected a single URI string parameter", null));
      }
      return uri;
    }).thenCompose(uri -> whenParsed(uri).thenApplyAsync(ignored -> {
      List<String> components = new ArrayList<>();
      if (parseResults.containsKey(uri)) {
        try {
          for (AstInfo info : parseResults.get(uri).getAstInfos()) {
            if (info instanceof NodeInfo || info instanceof FunctionInfo || info instanceof TypeDeclInfo || info instanceof ConstDeclInfo || info instanceof LemmaInfo) {
              client.logMessage(new MessageParams(MessageType.Info, info.getJson()));
              components.add(replacePathWithUri(info.getJson(), uri,
                  info.getFile()));
            }
          }
        } catch (URISyntaxException e) {
          throw new ResponseErrorException(new ResponseError(
              ResponseErrorCode.InternalError, "Failed to resolve component URI: " + e.getMessage(), e));
        }
      }
      return components;
    }));
  }

  private String extractSingleStringParam(JsonElement params, String methodName) {
    if (params == null || params.isJsonNull()) {
      return null;
    }

    if (params.isJsonPrimitive() && params.getAsJsonPrimitive().isString()) {
      return params.getAsString();
    }

    if (params.isJsonArray()) {
      JsonArray array = params.getAsJsonArray();
      if (array.size() == 1) {
        JsonElement first = array.get(0);
        if (first != null && first.isJsonPrimitive() && first.getAsJsonPrimitive().isString()) {
          return first.getAsString();
        }
      }
    }

    throw new ResponseErrorException(new ResponseError(
        ResponseErrorCode.InvalidParams,
        "Invalid parameters for " + methodName + ": expected a single string or a one-element array",
        null));
  }

  /**
   * The analysis results of an open document, for an analysis of component
   * {@code name}.
   */
  private Map<String, NodeResult> openAnalysisResults(String uri, String name) {
    // The maps don't take null keys, so reject a missing uri or name here.
    if (uri == null || name == null) {
      throw new ResponseErrorException(new ResponseError(
          ResponseErrorCode.InvalidParams, "Expected a document URI and a component name", null));
    }
    Map<String, NodeResult> results = analysisResults.get(uri);
    if (results == null) {
      throw new ResponseErrorException(new ResponseError(
          ResponseErrorCode.InvalidParams, "File not open: " + uri, null));
    }
    return results;
  }

  @JsonRequest(value = "kind2/minimalCutSet", useSegment = false)
  public CompletableFuture<List<String>> minimalCutSet(String rawUri, String name, String compKind) {
    return CompletableFutures.computeAsync(cancelToken -> {
      String uri = normalizeUri(rawUri);
      client.logMessage(new MessageParams(MessageType.Info,
          "Checking minimal cut sets of component " + name + " in " + uri + "..."));
      // Read the version before the text (in getText), so an edit in between
      // only makes this analysis look out of date, never current.
      DocumentVersion version = documentVersions.get(uri);
      Map<String, NodeResult> results = openAnalysisResults(uri, name);
      results.remove(name);
      Result result = new Result();
      IProgressMonitor monitor =
          monitorFrom(() -> cancelToken != null && cancelToken.isCanceled());

      ResultListener listener = new ResultListener() {
          public void onUpdate(Result result){
            List<String> json = handleMCSResult(result, uri, version, results);
            client.minimalCutSetResultUpdate(uri, name,json);
          } 
        };

      try {
        Kind2Api api = getCheckKind2Api(name, compKind);
        configureIncludeContext(api, uri);

        api.enable(Module.MCS);
        api.execute(getText(uri), 
                            result, 
                            monitor,
                            listener);
      } catch (Kind2Exception | IOException | URISyntaxException
          | InterruptedException | ExecutionException
          | IllegalArgumentException e) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InternalError, errorMessage(e), e));
      }

      if (cancelToken.isCanceled()) {
        client.logMessage(
            new MessageParams(MessageType.Info, "MCS cancelled."));
        // Throw an exception for the launcher to handle.
        cancelToken.checkCanceled();
      }
      client.minimalCutSetComplete(uri, name);
      return handleMCSResult(result, uri, version, results);
    });
  }

  private List<String> handleMCSResult(Result result, String uri,
      DocumentVersion version, Map<String, NodeResult> results){
    for (Map.Entry<String, NodeResult> entry : result.getResultMap()
          .entrySet()) {
        results.put(entry.getKey(), entry.getValue());
      }

      List<Diagnostic> diagnostics = new ArrayList<>();
      for (Log log : result.getAllKind2Logs()) {
        Diagnostic diagnostic = logToDiagnostic(log);
        if (diagnostic != null) {
          diagnostics.add(diagnostic);
        }
      }
      publishAnalysisDiagnostics(uri, version, diagnostics);

      checkLog(result);
      List<String> mcss = new LinkedList<>();
      for(JsonElement ele: JsonParser.parseString(result.getJson()).getAsJsonArray()){
        JsonObject obj = ele.getAsJsonObject();
        if(obj.get("objectType").getAsString().equals("modelElementSet")){
          if(obj.get("class").getAsString().equals("mcs")){
            mcss.add(obj.toString());
          }
        }
      }

      List<String> nodeResults = new ArrayList<>();
      nodeResults.add("{\"mcsAnalysis\": " + mcss.toString() + "}");
      return nodeResults;
  }

  @JsonRequest(value = "kind2/check", useSegment = false)
  public CompletableFuture<List<String>> check(String rawUri, String name, String compKind) {
    return CompletableFutures.computeAsync(cancelToken -> {
      String uri = normalizeUri(rawUri);
      client.logMessage(new MessageParams(MessageType.Info,
          "Checking component " + name + " in " + uri + "..."));
      // Read the version before the text (in getText), so an edit in between
      // only makes this analysis look out of date, never current.
      DocumentVersion version = documentVersions.get(uri);
      Map<String, NodeResult> results = openAnalysisResults(uri, name);
      results.remove(name);
      Result result = new Result();
      IProgressMonitor monitor =
          monitorFrom(() -> cancelToken != null && cancelToken.isCanceled());

      try {
        Kind2Api api = getCheckKind2Api(name, compKind);
        configureIncludeContext(api, uri);
        ResultListener listener = new ResultListener() {
          public void onUpdate(Result result){
            List<String> json = handleCheckResult(result, uri, version, results);
            client.checkResultUpdate(uri, name,json);
          } 
        };

        api.execute(getText(uri), 
                            result, 
                            monitor,
                            listener
                          );
      } catch (Kind2Exception | IOException | URISyntaxException
          | InterruptedException | ExecutionException
          | IllegalArgumentException e) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InternalError, errorMessage(e), e));
      }

      if (cancelToken.isCanceled()) {
        client.logMessage(
            new MessageParams(MessageType.Info, "Check cancelled."));
        // Throw an exception for the launcher to handle.
        cancelToken.checkCanceled();
      }
      client.checkComplete(uri, name);
      return handleCheckResult(result, uri, version, results);
    });
  }

  private List<String> handleCheckResult(Result result, String uri,
      DocumentVersion version, Map<String, NodeResult> results) {
    
      for (Map.Entry<String, NodeResult> entry : result.getResultMap()
          .entrySet()) {
        results.put(entry.getKey(), entry.getValue());
      }

      List<Diagnostic> diagnostics = new ArrayList<>();
      for (Log log : result.getAllKind2Logs()) {
        Diagnostic diagnostic = logToDiagnostic(log);
        if (diagnostic != null) {
          diagnostics.add(diagnostic);
        }
      }
      publishAnalysisDiagnostics(uri, version, diagnostics);

      checkLog(result);
      List<String> ivcs = new LinkedList<>();
      String must = "";
      for(JsonElement ele: JsonParser.parseString(result.getJson()).getAsJsonArray()){
        JsonObject obj = ele.getAsJsonObject();
        if(obj.get("objectType").getAsString().equals("modelElementSet")){
          if(obj.get("class").getAsString().equals("ivc")){
            ivcs.add(obj.toString());
          } else if (obj.get("class").getAsString().equals("must")){
            must = obj.toString();
          }
        }
      }


      List<String> nodeResults = new ArrayList<>();

      for (Map.Entry<String, NodeResult> entry : result.getResultMap()
          .entrySet()) {
        List<String> analyses = new ArrayList<>();
        for (Analysis analysis : entry.getValue().getAnalyses()) {
          String json = analysis.getJson();
          json = json.substring(0, json.length() - 2) + ",\"properties\": ";
          List<String> properties = analysis.getProperties().stream().map(p -> {
            try {
              return replacePathWithUri(p.getJson(), uri, p.getFile());
            } catch (URISyntaxException e) {
              throw new ResponseErrorException(new ResponseError(
                  ResponseErrorCode.InternalError, "Failed to resolve property URI: " + e.getMessage(), e));
            }
          }).collect(Collectors.toList());
          json = json + properties.toString() + 
                (ivcs.isEmpty() ? "" : (",\n \"ivcAnalysis\" : " + ivcs.toString())) +
                (must.equals("") ? "" : (",\n \"ivcMust\" : " + must)) +
                '}';
          analyses.add(json);
        }
        String json = "{\"name\": \"" + entry.getKey() + "\",\"analyses\": "
            + analyses.toString() + "}";
        nodeResults.add(json);
      }

      return nodeResults;
  }
  @JsonRequest(value = "kind2/realizability", useSegment = false)
  public CompletableFuture<List<String>> realizability(String rawUri, String name, String compKind) {
    return CompletableFutures.computeAsync(cancelToken -> {
      String uri = normalizeUri(rawUri);
      client.logMessage(new MessageParams(MessageType.Info,
          "Checking realizability of component " + name + " in " + uri + "..."));
      // Read the version before the text (in getText), so an edit in between
      // only makes this analysis look out of date, never current.
      DocumentVersion version = documentVersions.get(uri);
      Map<String, NodeResult> results = openAnalysisResults(uri, name);
      results.remove(name);
      Result result = new Result();
      IProgressMonitor monitor =
          monitorFrom(() -> cancelToken != null && cancelToken.isCanceled());
      ResultListener listener = new ResultListener() {
          public void onUpdate(Result result){
            List<String> json = handleRealizabilityResult(result, uri, version, results);
            client.realizabilityResultUpdate(uri, name, json);
          } 
        };


      try {
        Kind2Api api = getCheckKind2Api(name, compKind);
        configureIncludeContext(api, uri);
        api.enable(Module.CONTRACTCK);
        api.execute(getText(uri), 
                            result, 
                            monitor,
                            listener);
      } catch (Kind2Exception | IOException | URISyntaxException
          | InterruptedException | ExecutionException
          | IllegalArgumentException e) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InternalError, errorMessage(e), e));
      }

      if (cancelToken.isCanceled()) {
        client.logMessage(
            new MessageParams(MessageType.Info, "Check cancelled."));
        // Throw an exception for the launcher to handle.
        cancelToken.checkCanceled();
      }
      client.realizabilityComplete(uri, name);
      return handleRealizabilityResult(result, uri, version, results);
      
    });
  }

  private List<String> handleRealizabilityResult(Result result, String uri,
      DocumentVersion version, Map<String, NodeResult> results){
    for (Map.Entry<String, NodeResult> entry : result.getResultMap()
          .entrySet()) {
        results.put(entry.getKey(), entry.getValue());
      }

      List<Diagnostic> diagnostics = new ArrayList<>();
      for (Log log : result.getAllKind2Logs()) {
        Diagnostic diagnostic = logToDiagnostic(log);
        if (diagnostic != null) {
          diagnostics.add(diagnostic);
        }
      }
      publishAnalysisDiagnostics(uri, version, diagnostics);

      checkLog(result);

      List<String> nodeResults = new ArrayList<>();

      for (Map.Entry<String, NodeResult> entry : result.getResultMap()
          .entrySet()) {
        List<String> analyses = new ArrayList<>();
        for (Analysis analysis : entry.getValue().getAnalyses()) {
          String json = analysis.getJson();

          // Add realizability info
          json = json.substring(0, json.length() - 2) ;
          RealizabilityResult res = analysis.getRealizabilityResult();
          if (res != null){
            json = json + ",\"realizabilityResult\": " + "\"" + res.toString() + "\" ,"+ getConflictingSetOf(result, analysis.getContext()) ;
          }
          json += '}';
          analyses.add(json);
        }
        String json = "{\"name\": \"" + entry.getKey() + "\",\"analyses\": "
            + analyses.toString() + "}";
        nodeResults.add(json);
      }
      return nodeResults;
  }

  private String getConflictingSetOf(Result result, String context){
    JsonArray json = JsonParser.parseString(result.getJson()).getAsJsonArray();
    boolean inCorrectContext = false;
    for( JsonElement ele : json){
      JsonObject obj = ele.getAsJsonObject();
      //checks need to be in order to avoid nulls
      if (!inCorrectContext && obj.has("objectType") && 
         obj.get("objectType").getAsString().equals("analysisStart") && 
         obj.has("context") && 
         obj.get("context").getAsString().equals(context) )
      {
          inCorrectContext = true;
      }
      else if( inCorrectContext && obj.has("objectType") && 
         obj.get("objectType").getAsString().equals("realizabilityCheck") && 
         obj.get("result").getAsString().equals("unrealizable"))
      {
        return "\"conflictingSet\" :" + obj.get("conflictingSet").getAsJsonObject().get("nodes").toString();
      } else if (obj.has("objectType") && 
        obj.get("objectType").getAsString().equals("analysisStop"))
      {
        break;
      }
    }
    return "\"conflictingSet\" : []";
  }
  @JsonRequest(value = "kind2/counterExample", useSegment = false)
  public CompletableFuture<String> counterExample(String rawUri, String component,
      List<String> abs, List<String> concrete, String property) {
    return CompletableFuture.supplyAsync(() -> {
      String uri = normalizeUri(rawUri);
      // The maps don't take null keys, so answer a missing uri or component here.
      if (uri == null || component == null || !analysisResults.containsKey(uri)) {
        return null;
      }
      if (!analysisResults.get(uri).containsKey(component)) {
        return null;
      }
      for (Analysis analysis : analysisResults.get(uri).get(component)
          .getAnalyses()) {
        if (analysis.getAbstractNodes().equals(abs)
            && analysis.getConcreteNodes().equals(concrete)) { 
          for (Property prop : analysis.getFalsifiedProperties()) {
            if (prop.getJsonName().equals(property)) {
              return prop.getCounterExample().getJson();
            }
          }
          for (Property prop : analysis.getReachableProperties()) {
            if (prop.getJsonName().equals(property)) {
              return prop.getExampleTrace().getJson();
            }
          }
        }
      }
      return null;
    });
  }

  // @JsonRequest(value = "kind2/deadlock", useSegment = false)
  // public CompletableFuture<String> deadlock(String uri, String component) {
  //   return deadlock(uri, component, "");
  // }

  @JsonRequest(value = "kind2/deadlock", useSegment = false)
  public CompletableFuture<String> deadlock(String rawUri, String component, String context) {
    return CompletableFuture.supplyAsync(() -> {
      String uri = normalizeUri(rawUri);
      // The maps don't take null keys, so answer a missing uri or component here.
      if (uri == null || component == null || !analysisResults.containsKey(uri)) {
        return null;
      }
      if (!analysisResults.get(uri).containsKey(component)) {
        return null;
      }
      for (Analysis analysis : analysisResults.get(uri).get(component).getAnalyses()) {
        if (analysis.getContext().equals(context)) {
          return analysis.getDeadlock();
        }
      }
      return null;
    });
  }

  private SolverOption stringToSolver(String solver) {
    switch (solver.toUpperCase()) {
    case "BITWUZLA":
      return SolverOption.BITWUZLA;
    case "CVC5":
      return SolverOption.CVC5;
    case "MATHSAT":
      return SolverOption.MATHSAT;
    case "SMTINTERPOL":
      return SolverOption.SMTINTERPOL;
    case "YICES":
      return SolverOption.YICES;
    case "YICES2":
      return SolverOption.YICES2;
    case "Z3":
      return SolverOption.Z3;
    default:
      return null;
    }
  }

  private QESolverOption stringToQESolver(String solver) {
    switch (solver.toUpperCase()) {
    case "CVC5":
      return QESolverOption.CVC5;
    case "Z3":
      return QESolverOption.Z3;
    default:
      return null;
    }
  }

  private ITPSolverOption stringToITPSolver(String solver) {
    switch (solver.toUpperCase()) {
    case "CVC5QE":
      return ITPSolverOption.CVC5QE;
    case "MATHSAT":
      return ITPSolverOption.MATHSAT;
    case "OPENSMT":
      return ITPSolverOption.OPENSMT;
    case "SMTINTERPOL":
      return ITPSolverOption.SMTINTERPOL;
    case "Z3QE":
      return ITPSolverOption.Z3QE;
    default:
      return null;
    }
  }

  private Module stringToModule(String level) {
    switch (level.toUpperCase()) {
    case "IC3":
      return Module.IC3;
    case "IC3QE":
      return Module.IC3QE;
    case "IC3IA":
      return Module.IC3IA;
    case "BMC":
      return Module.BMC;
    case "IND":
      return Module.IND;
    case "IND2":
      return Module.IND2;
    case "INVGEN":
      return Module.INVGEN;
    case "INVGENOS":
      return Module.INVGENOS;
    case "INVGENINT":
      return Module.INVGENINT;
    case "INVGENINTOS":
      return Module.INVGENINTOS;
    case "INVGENMACH":
      return Module.INVGENMACH;
    case "INVGENMACHOS":
      return Module.INVGENMACHOS;
    case "INVGENREAL":
      return Module.INVGENREAL;
    case "INVGENREALOS":
      return Module.INVGENREALOS;
    case "C2I":
      return Module.C2I;
    case "interpreter":
      return Module.interpreter;
    case "MCS":
      return Module.MCS;
    case "CONTRACTCK":
      return Module.CONTRACTCK;
    default:
      throw new IllegalArgumentException("Error: Unknown module.");
    }
  }

private MCSCategory stringToMCSCategory(String cat){
    switch (cat) {
      case "node_calls":
        return MCSCategory.NODE_CALLS;
      case "contracts":
        return MCSCategory.CONTRACTS;
      case "equations":
        return MCSCategory.EQUATIONS;
      case "assertions":
        return MCSCategory.ASSERTIONS;
      case "annotations":
        return MCSCategory.ANNOTATIONS;
      default:
        throw new IllegalArgumentException("String given to helper function is not an IVC category");
    }
  }

  private IVCCategory stringToIVCCategory(String cat){
    switch (cat) {
      case "node_calls":
        return IVCCategory.NODECALLS;
      case "contracts":
        return IVCCategory.CONTRACTS;
      case "equations":
        return IVCCategory.EQUATIONS;
      case "assertions":
        return IVCCategory.ASSERTIONS;
      case "annotations":
        return IVCCategory.ANNOTATIONS;
      default:
        throw new IllegalArgumentException("String given to helper function is not an IVC category");
    }
  }


  private LogLevel stringToLevel(String level) {
    switch (level.toUpperCase()) {
    case "OFF":
      return LogLevel.OFF;
    case "FATAL":
      return LogLevel.FATAL;
    case "ERROR":
      return LogLevel.ERROR;
    case "WARN":
      return LogLevel.WARN;
    case "NOTE":
      return LogLevel.NOTE;
    case "INFO":
      return LogLevel.INFO;
    case "DEBUG":
      return LogLevel.DEBUG;
    case "TRACE":
      return LogLevel.TRACE;
    default:
      throw new IllegalArgumentException("Error: Unknown log level.");
    }
  }

  private void setSmtSolverPaths(Kind2Api api,
      JsonObject smtConfigs) throws InterruptedException, ExecutionException {
    if (!smtConfigs.get("bitwuzla_bin").getAsString()
        .equals("bitwuzla")) {
      api.setBitwuzlaBin(smtConfigs.get("bitwuzla_bin").getAsString());
    }
    if (!smtConfigs.get("cvc5_bin").getAsString().equals("cvc5")) {
      api.setcvc5Bin(smtConfigs.get("cvc5_bin").getAsString());
    }
    if (!smtConfigs.get("mathsat_bin").getAsString().equals("mathsat")) {
      api.setMathSATBin(smtConfigs.get("mathsat_bin").getAsString());
    }
    if (!smtConfigs.get("opensmt_bin").getAsString().equals("opensmt")) {
      api.setOpenSMTBin(smtConfigs.get("opensmt_bin").getAsString());
    }
    if (!smtConfigs.get("smtinterpol_jar").getAsString().equals("smtinterpol.jar")) {
      api.setSmtInterpolJar(smtConfigs.get("smtinterpol_jar").getAsString());
    }
    if (!smtConfigs.get("yices_bin").getAsString().equals("yices")) {
      api.setYicesBin(smtConfigs.get("yices_bin").getAsString());
    }
    if (!smtConfigs.get("yices2_bin").getAsString().equals("yices-smt2")) {
      api.setYices2Bin(smtConfigs.get("yices2_bin").getAsString());
    }
    if (smtConfigs.get("z3_bin").getAsString().equals("")) {
      api.setZ3Bin(client.getDefaultZ3Path().get());
    } else if (!smtConfigs.get("z3_bin").getAsString().equals("z3")) {
      api.setZ3Bin(smtConfigs.get("z3_bin").getAsString());
    }
  }

  public Kind2Api getPresetKind2Api()
      throws InterruptedException, ExecutionException {
    ConfigurationItem kind2Options = new ConfigurationItem();
    kind2Options.setSection("kind2");
    JsonObject configs = (JsonObject) this.client
        .configuration(new ConfigurationParams(Arrays.asList(kind2Options)))
        .get().get(0);

    String configuredPath = null;
    if (safeMode) {
      configuredPath = getRequiredEnv("KIND2_PATH");
      if (configuredPath == null || configuredPath.trim().isEmpty()) {
        client.showMessage(new MessageParams(MessageType.Error,
            "Safe mode is enabled, but KIND2_PATH is not set."));
        return null;
      }
      Kind2Api.KIND2 = configuredPath;
    } else {
      if (configs.has("kind2_path") && !configs.get("kind2_path").isJsonNull()) {
        configuredPath = configs.get("kind2_path").getAsString();
      }

      Path projectRootKind2 = Paths.get(System.getProperty("user.dir"), "kind2");
      if (configuredPath != null && !configuredPath.trim().isEmpty()) {
        // Respect explicit user configuration even if the target is temporarily missing.
        Kind2Api.KIND2 = configuredPath;
      } else {
        String inferredPath = client.getDefaultKind2Path().get();
        if (inferredPath.startsWith("/static/devextensions/")) {
          Kind2Api.KIND2 = projectRootKind2.toString();
        } else {
          Kind2Api.KIND2 = inferredPath;
        }
      }
    }

    if (Kind2Api.KIND2 == null || Kind2Api.KIND2.trim().isEmpty()) {
      client.showMessage(new MessageParams(MessageType.Error,
          "Kind 2 executable path is blank. Set kind2.kind2_path in settings."));
      return null;
    }

    Path p = Paths.get(Kind2Api.KIND2);

    if (!Files.exists(p) || !Files.isExecutable(p)) {
        client.showMessage(new MessageParams(MessageType.Error, "Kind 2 executable not found at " + p));    
        return null;
    }
    Kind2Api api = new Kind2Api();
    api.setSafeMode(safeMode);

    JsonObject smtConfigs = configs.get("smt").getAsJsonObject();
    SolverOption solver = stringToSolver(
        smtConfigs.get("smt_solver").getAsString());
    if (solver != null) {
      api.setSmtSolver(solver);
    }

    QESolverOption qe_solver = stringToQESolver(
        smtConfigs.get("smt_qe_solver").getAsString());
    if (qe_solver != null) {
      api.setQESmtSolver(qe_solver);
    }
    ITPSolverOption itp_solver = stringToITPSolver(
        smtConfigs.get("smt_itp_solver").getAsString());
    if (itp_solver != null) {
      api.setITPSmtSolver(itp_solver);
    }
    if (safeMode) {
      Double cpuUsage = getSafeModeCpuUsage();
      String memoryUsage = getSafeModeMemoryUsage();
      String swapUsage = getSafeModeSwapUsage();
      client.logMessage(new MessageParams(MessageType.Info, "Setting CPU Usage to " + cpuUsage + ", memory to " + memoryUsage + ", swap to " + swapUsage));
      if(cpuUsage != null) api.setSafeModeCpuUsage(cpuUsage);
      if(memoryUsage != null) api.setSafeModeMemoryUsage(memoryUsage);
      if(swapUsage != null) api.setSafeModeSwapUsage(swapUsage);
      boolean succeeded = applyServerConfiguredSolverPaths(api);
      if(!succeeded) {
        return null;
      }
    } else {
      setSmtSolverPaths(api, smtConfigs);
    }
    if (!configs.get("log_level").getAsString().equals("note")) {
      api.setLogLevel(stringToLevel(configs.get("log_level").getAsString()));
    }
    return api;
  }

  public Kind2Api getCheckKind2Api(String name, String compKind)
      throws InterruptedException, ExecutionException {
    ConfigurationItem kind2Options = new ConfigurationItem();
    kind2Options.setSection("kind2");
    JsonObject configs = (JsonObject) this.client
        .configuration(new ConfigurationParams(Arrays.asList(kind2Options)))
        .get().get(0);
    Kind2Api api = getPresetKind2Api();
    

    //The settings below are not in the old version of the VS Code extension, the try-catch provides backwards compatibility.
    try{
      api.setIVC(configs.get("ivc").getAsBoolean());
      api.setIVCMustSet(configs.get("ivc_must").getAsBoolean());
      api.setIVCAll(configs.get("ivc_all").getAsBoolean());

    
      api.setMCSAll(configs.get("mcs_all").getAsBoolean());

      for(JsonElement ele: configs.get("ivc_categories").getAsJsonArray()){
        api.setIVCCategory(stringToIVCCategory(ele.getAsString()));
      }
      for(JsonElement ele: configs.get("mcs_categories").getAsJsonArray()){
        api.setMCSCategory(stringToMCSCategory(ele.getAsString()));
      }
      api.setIVCUCTimeout(configs.get("ivc_uc_to").getAsInt());
      api.setMinimizeProgram(configs.get("minimize_program").getAsString());

    } catch (NullPointerException e) {
      client.logMessage(new MessageParams(MessageType.Warning, "Old version of VS Code extension detected."));
    }
   

    // Should potentially translate all api setting assignments to be like those above, unless its better to make less api method calls?

    if (!configs.get("smt").getAsJsonObject().get("check_sat_assume")
        .getAsBoolean()) {
      api.setCheckSatAssume(false);
    }
    if (configs.get("ind").getAsJsonObject().get("ind_print_cex")
        .getAsBoolean()) {
      api.setIndPrintCex(true);
    }
    if (configs.get("ic3ia").getAsJsonObject().get("max").getAsInt() != 2) {
      api.setIC3IAMax(configs.get("ic3ia").getAsJsonObject().get("max").getAsInt());
    }
    if (configs.get("test").getAsJsonObject().get("testgen").getAsBoolean()) {
      api.setTestgen(true);
    }
    if (configs.get("contracts").getAsJsonObject().get("compositional")
        .getAsBoolean()) {
      api.setCompositional(true);
    }
    if (configs.get("certif").getAsJsonObject().get("certif").getAsBoolean()) {
      api.setIndPrintCex(true);
    }
    if (!configs.get("output_dir").getAsString().equals("")) {
      api.outputDir(configs.get("output_dir").getAsString());
    }
    if (configs.get("timeout").getAsFloat() != 0) {
      api.setTimeout(configs.get("timeout").getAsFloat());
    }
    for (JsonElement option : configs.get("modules").getAsJsonArray()) {
      api.enable(stringToModule(option.getAsString()));
    }
    if (configs.get("modular").getAsBoolean()) {
      api.setModular(true);
    }
    if (!configs.get("slice_nodes").getAsBoolean()) {
      api.setSliceNodes(false);
    }
    if (!configs.get("check_reach").getAsBoolean()) {
      api.setCheckReach(false);
    }
    if (!configs.get("check_nonvacuity").getAsBoolean()) {
      api.setCheckNonvacuity(false);
    }
    if (!configs.get("check_subproperties").getAsBoolean()) {
      api.setCheckSubproperties(false);
    }
    ArrayList<String> otherOptions = new ArrayList<>();
    for (JsonElement option : configs.get("other_options").getAsJsonArray()) {
      otherOptions.add(option.getAsString());
    }
    api.setOtherOptions(otherOptions);
    switch(compKind){
      case "paramDecl":
      case "constDecl":
        api.setLusMainConst(name);
        break;
      case "nodeDecl":
      case "lemmaDecl":
        api.setLusMain(name);
        break;
      case "typeDecl":
        api.setLusMainType(name);
        break;
      default:
        throw new RuntimeException("Component kind must be of the type \"constDecl\",\"paramDecl\",\"typeDecl\",\"lemmaDecl\", or \"nodeDecl\". Got " + compKind);
    }
    return api;
  }

  @JsonRequest(value = "kind2/interpret", useSegment = false)
  public CompletableFuture<String> interpret(String rawUri, String main,
      String json) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        String uri = normalizeUri(rawUri);
        Kind2Api api = getPresetKind2Api();
        configureIncludeContext(api, uri);
        return api.interpret(getText(uri), main, json);
      } catch (URISyntaxException | InterruptedException
          | ExecutionException | IOException
          | IllegalArgumentException e) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InternalError, errorMessage(e), e));
      }
    });
  }

  @JsonRequest(value = "kind2/getKind2Cmd", useSegment = false)
  public CompletableFuture<List<String>> getKind2Cmd(String rawUri, String main) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        String uri = normalizeUri(rawUri);
        URI parsedUri = new URI(uri);
        if (!"file".equalsIgnoreCase(parsedUri.getScheme())) {
          throw new ResponseErrorException(new ResponseError(
              ResponseErrorCode.InvalidParams,
              "Cannot get a Kind 2 command for a non-file document: " + uri, null));
        }
        Kind2Api api = getCheckKind2Api(main, "nodeDecl");
        configureIncludeContext(api, uri);
        List<String> cmd = api.getOptions();
        cmd.set(0, Kind2Api.KIND2);
        cmd.add(Paths.get(parsedUri).toString());
        return cmd;
      } catch (InterruptedException | ExecutionException
          | URISyntaxException | IllegalArgumentException e) {
        throw new ResponseErrorException(new ResponseError(
            ResponseErrorCode.InternalError, errorMessage(e), e));
      }
    });
  }

  @Override
  public CompletableFuture<Object> shutdown() {
    return CompletableFuture.supplyAsync(() -> {
      // Every parse is now out of date, so running ones cancel their Kind 2
      // run. Wait for them, so no Kind 2 process (or safe-mode container) is
      // still running when the client tells the server to exit.
      // Not shutdownNow: a parse that is still stopping its Kind 2 run (e.g.
      // waiting on docker kill) shouldn't be interrupted. The threads are
      // daemons, so they don't keep the server from exiting.
      parseExecutor.shutdown();
      parseScheduler.shutdownNow();
      // Pending parses will never run, so don't keep requests waiting on them.
      documentVersions.values().forEach(DocumentVersion::release);
      // Waits for every parse the executor accepted, including one handed to
      // it just before shutdown. After the timeout, shut down anyway.
      try {
        parseExecutor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return 0;
    });
  }

  @Override
  public void exit() {
  }
  /**
   * The message to send the client for an exception: the first message along its causes.
   * This produces more informative errors.
   */
  static String errorMessage(Throwable e) {
    Throwable innermost = e;
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t.getMessage() != null && !t.getMessage().isEmpty()) {
        return t.getMessage();
      }
      innermost = t;
    }
    StackTraceElement[] trace = innermost.getStackTrace();
    return innermost.getClass().getSimpleName()
        + (trace.length > 0 ? " at " + trace[0] : "");
  }

  private static MessageParams getFatalErrorMessage(Throwable err){
    return new MessageParams(MessageType.Error, "Fatal error during parsing: " + err.getMessage() + ".\nPlease report this issue on GitHub with this error message (https://github.com/kind2-mc/kind2-language-server/issues)");
  }
  @Override
  public TextDocumentService getTextDocumentService() {
    return new TextDocumentService() {
      @Override
      public void didOpen(DidOpenTextDocumentParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        String text = params.getTextDocument().getText();
        openDocuments.put(uri, text);
        analysisResults.put(uri, new ConcurrentHashMap<>());
        startParse(uri, newDocumentVersion(uri, params.getTextDocument().getVersion()), text);
      }

      @Override
      public void didChange(DidChangeTextDocumentParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        if (uri == null || !openDocuments.containsKey(uri)) {
          // Only open documents are tracked, versioned and parsed.
          return;
        }
        String text = params.getContentChanges().get(0).getText();
        openDocuments.replace(uri, text);
        analysisResults.put(uri, new ConcurrentHashMap<>());
        // Parse at once after a quiet spell, else wait for a pause in typing.
        // Check before the new version cancels the older one's pending parse.
        DocumentVersion previous = documentVersions.get(uri);
        boolean wait = previous != null && previous.parsePendingOrRecent();
        DocumentVersion version =
            newDocumentVersion(uri, params.getTextDocument().getVersion());
        if (wait) {
          scheduleParse(uri, version, text);
        } else {
          startParse(uri, version, text, ParseTrigger.EDIT);
        }
      }

      @Override
      public void didClose(DidCloseTextDocumentParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        // Cancel any pending or running parse before forgetting the document.
        closeDocument(uri);
        openDocuments.remove(uri);
        analysisResults.remove(uri);
        client.updateComponents(uri, null);
      }

      @Override
      public void didSave(DidSaveTextDocumentParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        // The text is only included when the client honors includeText.
        if (params.getText() != null) {
          openDocuments.replace(uri, params.getText());
        }
        String text = openDocuments.get(uri);
        DocumentVersion version = documentVersions.get(uri);
        // Without parse on save, saving parses nothing, so nothing waits for it.
        if (text == null || version == null || !parseOnSave) {
          return;
        }
        // Saving doesn't change the text, so parse the latest version rather
        // than making a new one, which would also drop the diagnostics of
        // checks still running on it. An edit made after the save still makes
        // this parse out of date.
        // Requests wait for this parse too: the version's skipped edit parse
        // has already settled it.
        version.saved = new CompletableFuture<>();
        startParse(uri, version, text, ParseTrigger.SAVE);
      }

      @Override
      public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
          DocumentSymbolParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        // Wait for the latest parse, so the ranges match the client's text.
        // They can still be from an older version, as for an edit not yet
        // saved with parse on save, but are served anyway: VS Code asks for
        // symbols only after an edit, never after a save, so with parse on
        // save an empty answer would leave the outline empty until the
        // document is reopened.
        return whenParsed(uri).thenApplyAsync(ignored -> {
          List<Either<SymbolInformation, DocumentSymbol>> symbols = new ArrayList<>();
          if (parseResults.containsKey(uri)) {
            for (AstInfo info : parseResults.get(uri).getAstInfos()) {
              if (info.getFile() == null) {
                Position startPos = new Position(
                    Integer.parseInt(info.getStartLine()) - 1,
                    Integer.parseInt(info.getStartColumn()) - 1);
                Position endPos = new Position(
                    Integer.parseInt(info.getEndLine()) - 1,
                    Integer.parseInt(info.getEndColumn()) - 1);
                Range range = new Range(startPos, endPos);
                SymbolKind kind;
                if (info instanceof TypeDeclInfo) {
                  kind = SymbolKind.Class;
                } else if (info instanceof ConstDeclInfo) {
                  kind = SymbolKind.Constant;
                } else if (info instanceof NodeInfo) {
                  kind = SymbolKind.Method;
                } else if (info instanceof FunctionInfo) {
                  kind = SymbolKind.Function;
                } else if (info instanceof ContractInfo) {
                  kind = SymbolKind.Interface;
                } else if (info instanceof LemmaInfo) {
                  kind = SymbolKind.Function;
                } else {
                  kind = null;
                }
                symbols.add(Either.forRight(
                    new DocumentSymbol(info.getName(), kind, range, range)));
              }
            }
          }
          return symbols;
        });
      }

      private String getSymbolName(String text, Position pos) {
        List<String> lines = Arrays.asList(text.split("\r\n|\r|\n", -1));
        String line = lines.get(pos.getLine());
        if (pos.getCharacter() == line.length()) {
          return "";
        }
        int i = pos.getCharacter();
        while (i >= 0 && (Character.isLetterOrDigit(line.charAt(i))
            || line.charAt(i) == '_')) {
          i -= 1;
        }
        i++;
        int j = pos.getCharacter() + 1;
        while (j < line.length() && (Character.isLetterOrDigit(line.charAt(j))
            || line.charAt(j) == '_')) {
          j += 1;
        }
        return line.substring(i, j);
      }

      @Override
      public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
          DefinitionParams params) {
        String uri = normalizeUri(params.getTextDocument().getUri());
        // Wait for the latest parse, so the name read from the current text
        // and the positions from the parse agree. Results of an older version
        // (an edit not yet saved with parse on save, or a parse that took too
        // long) would give positions in older text, so then find nothing.
        return whenParsed(uri).thenApplyAsync(ignored -> {
          List<Location> decs = new ArrayList<>();
          Result results = latestParseResults(uri);
          if (results == null) {
            return Either.forLeft(decs);
          }
          String name;
          try {
            name = getSymbolName(getText(uri), params.getPosition());
          } catch (IOException | URISyntaxException e) {
            throw new ResponseErrorException(new ResponseError(
                ResponseErrorCode.ParseError, e.getMessage(), e));
          }
          for (AstInfo info : results.getAstInfos()) {
            if (info.getName().equals(name)) {
              Position startPos = new Position(
                  Integer.parseInt(info.getStartLine()) - 1,
                  Integer.parseInt(info.getStartColumn()) - 1);
              Position endPos = new Position(
                  Integer.parseInt(info.getEndLine()) - 1,
                  Integer.parseInt(info.getEndColumn()) - 1);
              String decUri = info.getFile() == null ? uri : info.getFile();
              Range decRange = new Range(startPos, endPos);
              decs.add(new Location(decUri, decRange));
            }
          }
          return Either.forLeft(decs);
        });
      }
    };
  }

  @Override
  public WorkspaceService getWorkspaceService() {
    return new WorkspaceService() {
      @Override
      public void didChangeConfiguration(DidChangeConfigurationParams params) {
        // Read the settings back rather than from params, which VS Code may
        // send without them.
        readSettings();
      }

      @Override
      public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
      }
    };
  }

  @Override
  public void connect(LanguageClient client) {
    this.client = (Kind2LanguageClient) client;
  }
}
