import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'l10n/l10n.dart';
import 'pocket_host.dart';
import 'ui/common/composer.dart';
import 'ui/common/overview_card.dart';
import 'ui/common/segmented_pill.dart';
import 'ui/common/status_dot.dart';
import 'ui/theme/app_icons.dart';
import 'ui/theme/theme.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  LicenseRegistry.addLicense(() async* {
    yield LicenseEntryWithLineBreaks(const [
      'dsh · DSH Go 前端',
    ], await rootBundle.loadString('assets/licenses/frontend.txt'));
    yield LicenseEntryWithLineBreaks(const [
      'JetBrains Mono',
    ], await rootBundle.loadString('assets/fonts/OFL.txt'));
    yield LicenseEntryWithLineBreaks(const [
      'dsh · AGPL-3.0',
    ], await rootBundle.loadString('assets/licenses/AGPL-3.0.txt'));
  });
  unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
  runApp(const PocketApp());
}

enum _Mode { tasks, chat }

class PocketApp extends StatefulWidget {
  const PocketApp({super.key, this.host = const PocketHost()});
  final PocketHost host;

  @override
  State<PocketApp> createState() => _PocketAppState();
}

class _PocketAppState extends State<PocketApp> with WidgetsBindingObserver {
  final _task = TextEditingController();
  final _chat = TextEditingController();
  final _focus = FocusNode();
  final _messages = ScrollController();
  final _messenger = GlobalKey<ScaffoldMessengerState>();
  final _navigator = GlobalKey<NavigatorState>();
  StreamSubscription<HostState>? _subscription;
  HostState? _state;
  _Mode _mode = _Mode.tasks;
  bool _loadingFailed = false;
  bool _submitting = false;
  int _version = 0;

  PocketHost get _host => widget.host;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    PocketHost.methods.setMethodCallHandler((call) async {
      if (call.method == 'showChat' && mounted) _pickMode(_Mode.chat);
    });
    _subscription = _host.updates.listen(
      _applyState,
      onError: (_) => unawaited(_refresh()),
    );
    unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    PocketHost.methods.setMethodCallHandler(null);
    unawaited(_subscription?.cancel());
    _messages.dispose();
    _focus.dispose();
    _task.dispose();
    _chat.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  Future<void> _refresh() async {
    final version = _version;
    try {
      final state = await _host.state();
      if (mounted && version == _version) _applyState(state);
    } on PlatformException catch (_) {
      if (mounted && _state == null) setState(() => _loadingFailed = true);
    } on MissingPluginException catch (_) {
      if (mounted && _state == null) setState(() => _loadingFailed = true);
    }
  }

  void _applyState(HostState state) {
    if (!mounted) return;
    final previous = _state?.messages;
    final changed =
        previous?.length != state.messages.length ||
        ((previous?.isNotEmpty ?? false) &&
            state.messages.isNotEmpty &&
            previous!.last != state.messages.last);
    _version++;
    setState(() {
      _state = state;
      _loadingFailed = false;
    });
    if (changed && _mode == _Mode.chat) _scrollToLatest();
  }

  void _scrollToLatest() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && _messages.hasClients)
        _messages.jumpTo(_messages.position.maxScrollExtent);
    });
  }

  void _showMessage(String message) {
    final messenger = _messenger.currentState;
    messenger?.hideCurrentSnackBar();
    messenger?.showSnackBar(SnackBar(content: Text(message)));
  }

  Future<bool> _invoke(String method, [Object? value]) async {
    try {
      final result = await _host.invoke(method, value);
      if (!mounted) return false;
      if (result == false) {
        _showMessage(
          method == 'startTask' ? '任务未开始，请检查模型和无障碍设置。' : '操作未执行，请检查当前状态。',
        );
        unawaited(_refresh());
        return false;
      }
      if (result is String && result.isNotEmpty) {
        _showMessage(result);
        unawaited(_refresh());
        return false;
      }
      unawaited(_refresh());
      return true;
    } on PlatformException catch (error) {
      if (mounted) _showMessage(error.message ?? '暂时无法执行，请重试。');
    } on MissingPluginException catch (_) {
      if (mounted) _showMessage('无法连接 PocketAgent。');
    }
    return false;
  }

  Future<void> _submit() async {
    if (_submitting || _state == null) return;
    final isTask = _mode == _Mode.tasks;
    final controller = isTask ? _task : _chat;
    final raw = controller.text;
    final text = raw.trim();
    if (text.isEmpty) return;
    setState(() => _submitting = true);
    final accepted = await _invoke(isTask ? 'startTask' : 'sendChat', text);
    if (!mounted) return;
    if (accepted && controller.text == raw) {
      controller.clear();
      _focus.unfocus();
    }
    setState(() => _submitting = false);
  }

  void _pickMode(_Mode mode) {
    if (_mode == mode) return;
    _focus.unfocus();
    setState(() => _mode = mode);
    unawaited(_invoke('chatVisible', mode == _Mode.chat));
    if (mode == _Mode.chat) _scrollToLatest();
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'dsh',
      debugShowCheckedModeBanner: false,
      scaffoldMessengerKey: _messenger,
      navigatorKey: _navigator,
      theme: buildLightTheme(glyphLocale: AppLocale.zhCN),
      darkTheme: buildDarkTheme(glyphLocale: AppLocale.zhCN),
      themeMode: _state?.theme ?? ThemeMode.system,
      locale: AppLocale.zhCN,
      localizationsDelegates: L10n.localizationsDelegates,
      supportedLocales: AppLocale.supported,
      home: Builder(builder: _buildHome),
    );
  }

  Widget _buildHome(BuildContext context) {
    final state = _state;
    return AnnotatedRegion<SystemUiOverlayStyle>(
      value: dshSystemOverlay(Theme.of(context).brightness),
      child: PopScope(
        canPop: false,
        onPopInvokedWithResult: (didPop, _) {
          if (didPop) return;
          if (_mode == _Mode.chat) {
            _pickMode(_Mode.tasks);
          } else {
            unawaited(_invoke('closeApp'));
          }
        },
        child: Scaffold(
          backgroundColor: Colors.transparent,
          drawer: state == null ? null : _drawer(state),
          body: AppBackdrop(
            child: SafeArea(
              child: Column(
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
                    child: _header(context, state),
                  ),
                  Expanded(
                    child: state == null
                        ? _loading()
                        : !state.noticeAccepted
                        ? _notice(context)
                        : Column(
                            children: [
                              Expanded(
                                child: _mode == _Mode.tasks
                                    ? _tasks(context, state)
                                    : _thread(context, state),
                              ),
                              _composerBottom(context, state),
                            ],
                          ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _header(BuildContext context, HostState? state) {
    final isChat = _mode == _Mode.chat;
    final theme = Theme.of(context);
    return GlassSurface(
      tier: GlassTier.chrome,
      borderRadius: AppShape.radiusLg,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 2),
        child: Row(
          children: [
            Builder(
              builder: (context) => IconButton(
                tooltip: '工具',
                onPressed: state == null
                    ? null
                    : () => Scaffold.of(context).openDrawer(),
                icon: const Icon(AppIcons.menu),
              ),
            ),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.center,
                children: [
                  Text(
                    isChat ? '聊天答疑' : '手机任务',
                    style: theme.textTheme.titleMedium,
                  ),
                  if (state?.model case final String model
                      when model.isNotEmpty)
                    Text(
                      model,
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: theme.colorScheme.onSurfaceVariant,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                ],
              ),
            ),
            IconButton(
              tooltip: '设置',
              onPressed: state?.noticeAccepted == true
                  ? () => _invoke('openNativeSettings')
                  : null,
              icon: const Icon(AppIcons.settings),
            ),
          ],
        ),
      ),
    );
  }

  Widget _loading() {
    return Center(
      child: _loadingFailed
          ? TextButton.icon(
              onPressed: _refresh,
              icon: const Icon(AppIcons.restart),
              label: const Text('无法读取应用状态，重试'),
            )
          : const CircularProgressIndicator(),
    );
  }

  Widget _notice(BuildContext context) {
    return Center(
      child: _readingWidth(
        child: OverviewCard(
          leading: const OverviewGlyph(AppIcons.phoneControl),
          title: const Text('开始使用 dsh'),
          subtitle: const Text('先查看手机操控与隐私说明。'),
          onTap: () => _invoke('openNotice'),
        ),
      ),
    );
  }

  Widget _readingWidth({required Widget child}) => Center(
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: AppSpace.readingWidth),
      child: child,
    ),
  );

  Widget _tasks(BuildContext context, HostState state) {
    final theme = Theme.of(context);
    final attention = state.attentionTitle;
    final action = switch (state.action) {
      'openSetup' => 'openSetup',
      'openAccessibility' => 'openAccessibility',
      'resumeTask' when state.canResume => 'resumeTask',
      _ => null,
    };
    return _readingWidth(
      child: ListView(
        padding: const EdgeInsets.fromLTRB(16, 24, 16, 12),
        children: [
          if (attention != null && attention.isNotEmpty)
            OverviewCard(
              margin: const EdgeInsets.only(bottom: 16),
              leading: OverviewGlyph(
                state.canResume ? AppIcons.restart : AppIcons.phoneControl,
              ),
              title: Text(attention),
              subtitle: state.attentionBody == null
                  ? null
                  : Text(state.attentionBody!),
              onTap: action == null ? null : () => _invoke(action),
            ),
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 20, 4, 20),
            child: Text('想让手机做什么？', style: theme.textTheme.headlineMedium),
          ),
          OverviewCard(
            margin: const EdgeInsets.only(bottom: 16),
            leading: const OverviewGlyph(AppIcons.phoneControl),
            title: const Text('手机操控'),
            subtitle: Text(
              state.accessibility.isEmpty ? '查看无障碍设置' : state.accessibility,
            ),
            onTap: () => _invoke('openAccessibility'),
            footer: state.taskRunning
                ? const OverviewFooter(tone: StatusTone.ok, text: '任务执行中')
                : null,
          ),
          if (state.shortcuts.isNotEmpty)
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final task in state.shortcuts)
                  ActionChip(
                    onPressed: state.taskRunning ? null : () => _fillTask(task),
                    label: Text(
                      task,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
              ],
            ),
        ],
      ),
    );
  }

  void _fillTask(String text) {
    _task.value = TextEditingValue(
      text: text,
      selection: TextSelection.collapsed(offset: text.length),
    );
    _focus.requestFocus();
  }

  Widget _thread(BuildContext context, HostState state) {
    final theme = Theme.of(context);
    return _readingWidth(
      child: ListView(
        controller: _messages,
        padding: const EdgeInsets.fromLTRB(16, 24, 16, 12),
        children: [
          if (state.messages.isEmpty)
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 20, 4, 20),
              child: Text('有什么想问的？', style: theme.textTheme.headlineMedium),
            ),
          for (final message in state.messages)
            _bubble(context, message.role, message.text),
          if (state.busy)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Row(
                children: [
                  const SizedBox.square(
                    dimension: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                  const SizedBox(width: 10),
                  Text('正在回答…', style: theme.textTheme.bodySmall),
                ],
              ),
            ),
          if (state.error case final String error when error.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text(
                error,
                style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.error,
                ),
              ),
            ),
          if (!state.busy && state.messages.lastOrNull?.role == 'user')
            Align(
              alignment: AlignmentDirectional.centerStart,
              child: TextButton.icon(
                onPressed: () => _invoke('retryChat'),
                icon: const Icon(AppIcons.restart),
                label: const Text('重试回答'),
              ),
            ),
        ],
      ),
    );
  }

  Widget _bubble(BuildContext context, String role, String text) {
    final theme = Theme.of(context);
    final user = role == 'user';
    final bubble = Padding(
      padding: const EdgeInsets.all(12),
      child: SelectableText(text, style: theme.textTheme.bodyLarge),
    );
    return Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: Align(
        alignment: user
            ? AlignmentDirectional.centerEnd
            : AlignmentDirectional.centerStart,
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxWidth: user ? 490 : AppSpace.readingWidth,
          ),
          child: Semantics(
            container: true,
            label: user ? '你' : 'dsh',
            child: user
                ? GlassSurface(
                    tier: GlassTier.card,
                    borderRadius: AppShape.radiusLg,
                    child: bubble,
                  )
                : bubble,
          ),
        ),
      ),
    );
  }

  Widget _composerBottom(BuildContext context, HostState state) {
    final keyboardShowing = MediaQuery.viewInsetsOf(context).bottom > 0;
    return Align(
      alignment: Alignment.bottomCenter,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: AppSpace.readingWidth),
        child: Padding(
          padding: EdgeInsets.fromLTRB(16, 4, 16, keyboardShowing ? 4 : 12),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              _composer(state),
              if (!keyboardShowing) ...[
                const SizedBox(height: 8),
                SizedBox(
                  width: 238,
                  child: SegmentedPill(
                    segments: const [
                      PillSegment(_Mode.tasks, '手机任务'),
                      PillSegment(_Mode.chat, '聊天答疑'),
                    ],
                    selected: _mode,
                    onChanged: _pickMode,
                  ),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Widget _composer(HostState state) {
    final isChat = _mode == _Mode.chat;
    final modeHasWork = isChat ? state.busy : state.requiresResume;
    final placeholder = switch ((
      isChat,
      state.taskRunning,
      state.requiresResume,
    )) {
      (_, true, _) => '手机任务执行中',
      (false, false, true) => '请先继续上一项任务',
      (true, false, _) => '输入问题',
      _ => '描述要执行的任务',
    };
    return Composer(
      key: ValueKey(_mode),
      controller: isChat ? _chat : _task,
      focusNode: _focus,
      placeholder: placeholder,
      sendLabel: isChat ? '发送问题' : '开始任务',
      maxLength: isChat ? 8000 : 2000,
      disabled: _submitting || state.taskRunning || modeHasWork,
      onSend: _submit,
      onStop: isChat && state.busy ? () => _invoke('stopChat') : null,
    );
  }

  Widget _drawer(HostState state) {
    return Drawer(
      child: SafeArea(
        child: Builder(
          builder: (context) {
            void open(String method) {
              Navigator.of(context).pop();
              unawaited(_invoke(method));
            }

            return ListView(
              children: [
                Padding(
                  padding: const EdgeInsets.all(18),
                  child: Text(
                    'dsh',
                    style: Theme.of(context).textTheme.headlineMedium,
                  ),
                ),
                ListTile(
                  leading: const Icon(AppIcons.phoneControl),
                  title: const Text('手机任务'),
                  selected: _mode == _Mode.tasks,
                  onTap: () {
                    Navigator.of(context).pop();
                    _pickMode(_Mode.tasks);
                  },
                ),
                ListTile(
                  leading: const Icon(AppIcons.chat),
                  title: const Text('聊天答疑'),
                  selected: _mode == _Mode.chat,
                  onTap: () {
                    Navigator.of(context).pop();
                    _pickMode(_Mode.chat);
                  },
                ),
                const Divider(),
                ListTile(
                  leading: const Icon(AppIcons.history),
                  title: const Text('任务历史'),
                  onTap: () => open('openHistory'),
                ),
                ListTile(
                  leading: const Icon(AppIcons.phoneControl),
                  title: const Text('语音与快捷指令'),
                  onTap: () => open('openTaskTools'),
                ),
                ListTile(
                  leading: const Icon(AppIcons.model),
                  title: const Text('模型设置'),
                  onTap: () => open('openSetup'),
                ),
                ListTile(
                  leading: const Icon(AppIcons.phoneControl),
                  title: const Text('无障碍设置'),
                  onTap: () => open('openAccessibility'),
                ),
                ListTile(
                  leading: const Icon(AppIcons.settings),
                  title: const Text('应用设置'),
                  onTap: () => open('openNativeSettings'),
                ),
                ListTile(
                  title: const Text('开源许可'),
                  onTap: () {
                    Navigator.of(context).pop();
                    final appContext = _navigator.currentContext;
                    if (appContext != null)
                      showLicensePage(
                        context: appContext,
                        applicationName: 'dsh',
                      );
                  },
                ),
                if (state.messages.isNotEmpty && _mode == _Mode.chat)
                  ListTile(
                    title: const Text('清空聊天记录'),
                    onTap: () {
                      Navigator.of(context).pop();
                      unawaited(_confirmClear());
                    },
                  ),
              ],
            );
          },
        ),
      ),
    );
  }

  Future<void> _confirmClear() async {
    final context = _navigator.currentContext;
    if (context == null) return;
    final accepted = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('清空聊天记录？'),
        content: const Text('这会删除本机的聊天记录，并停止当前回复。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('清空'),
          ),
        ],
      ),
    );
    if (accepted == true && mounted) await _invoke('clearChat');
  }
}
