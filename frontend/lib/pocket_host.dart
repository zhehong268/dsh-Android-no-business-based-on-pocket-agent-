import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

class PocketHost {
  const PocketHost();

  static const methods = MethodChannel('dev.pocketagent/frontend');
  static const events = EventChannel('dev.pocketagent/frontend/state');

  Future<HostState> state() async =>
      HostState.parse(await methods.invokeMethod<Object?>('state'));

  Stream<HostState> get updates =>
      events.receiveBroadcastStream().map(HostState.parse);

  Future<Object?> invoke(String method, [Object? argument]) =>
      methods.invokeMethod<Object?>(method, argument);
}

class HostState {
  const HostState({
    this.noticeAccepted = false,
    this.accessibility = '',
    this.action,
    this.attentionTitle,
    this.attentionBody,
    this.model,
    this.messages = const [],
    this.busy = false,
    this.error,
    this.shortcuts = const [],
    this.taskRunning = false,
    this.requiresResume = false,
    this.theme = ThemeMode.system,
  });

  factory HostState.parse(Object? raw) {
    final state = raw as Map<Object?, Object?>? ?? const {};
    return HostState(
      noticeAccepted: state['noticeAccepted'] == true,
      accessibility: state['accessibility'] as String? ?? '',
      action: state['action'] as String?,
      attentionTitle: state['attentionTitle'] as String?,
      attentionBody: state['attentionBody'] as String?,
      model: state['model'] as String?,
      messages: [
        for (final entry in (state['messages'] as List<Object?>? ?? const []))
          if (entry case {'role': final String role, 'text': final String text})
            (role: role, text: text),
      ],
      busy: state['busy'] == true,
      error: state['error'] as String?,
      shortcuts: (state['shortcuts'] as List<Object?>? ?? const [])
          .whereType<String>()
          .toList(),
      taskRunning: state['taskRunning'] == true,
      requiresResume: state['requiresResume'] == true,
      theme: switch (state['theme']) {
        'light' => ThemeMode.light,
        'dark' => ThemeMode.dark,
        _ => ThemeMode.system,
      },
    );
  }

  final bool noticeAccepted;
  final String accessibility;
  final String? action;
  final String? attentionTitle;
  final String? attentionBody;
  final String? model;
  final List<({String role, String text})> messages;
  final bool busy;
  final String? error;
  final List<String> shortcuts;
  final bool taskRunning;
  final bool requiresResume;
  final ThemeMode theme;

  bool get canResume => action == 'resumeTask' && !taskRunning;
}
