// Adapted from DSH Go v1.2.0 app/lib/ui/chat/composer.dart.
// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT

import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../theme/app_icons.dart';
import '../theme/theme.dart';

/// The Android host owns task and chat submission.
class Composer extends StatelessWidget {
  const Composer({
    super.key,
    required this.controller,
    required this.focusNode,
    required this.placeholder,
    required this.sendLabel,
    required this.maxLength,
    required this.onSend,
    this.onStop,
    this.disabled = false,
  });

  final TextEditingController controller;
  final FocusNode focusNode;
  final String placeholder;
  final String sendLabel;
  final int maxLength;
  final VoidCallback onSend;
  final VoidCallback? onStop;
  final bool disabled;

  static const _keySize = 44.0;
  static const _fontSize = 16.0;
  static const _lineHeight = 1.45;

  @override
  Widget build(BuildContext context) {
    final textStyle = Theme.of(context).textTheme.bodyLarge
        ?.copyWith(fontSize: _fontSize, height: _lineHeight);
    final line =
        MediaQuery.textScalerOf(context).scale(_fontSize) * _lineHeight;
    final available =
        MediaQuery.sizeOf(context).height -
        MediaQuery.viewInsetsOf(context).bottom;
    final maxLines = (available * 0.35 / line).floor().clamp(2, 6);
    return GlassSurface(
      tier: GlassTier.chrome,
      borderRadius: AppShape.radiusXl,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 6, 6, 6),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.end,
          children: [
            Expanded(
              child: TextField(
                controller: controller,
                focusNode: focusNode,
                enabled: !disabled,
                minLines: 1,
                maxLines: maxLines,
                maxLength: maxLength,
                style: textStyle,
                decoration: InputDecoration(
                  hintText: placeholder,
                  border: InputBorder.none,
                  enabledBorder: InputBorder.none,
                  focusedBorder: InputBorder.none,
                  disabledBorder: InputBorder.none,
                  filled: false,
                  counterText: '',
                  isDense: true,
                  contentPadding: EdgeInsets.symmetric(
                    vertical: math.max(4.0, (_keySize - line) / 2),
                  ),
                ),
              ),
            ),
            const SizedBox(width: 6),
            ValueListenableBuilder(
              valueListenable: controller,
              builder: (context, value, _) {
                final stop = onStop != null;
                final action =
                    onStop ??
                    (!disabled && value.text.trim().isNotEmpty ? onSend : null);
                final colors = Theme.of(context).colorScheme;
                return IconButton(
                  tooltip: stop ? '停止生成' : sendLabel,
                  constraints: const BoxConstraints.tightFor(
                    width: _keySize,
                    height: _keySize,
                  ),
                  onPressed: action,
                  style: IconButton.styleFrom(
                    backgroundColor: colors.primary,
                    foregroundColor: colors.onPrimary,
                    disabledBackgroundColor: colors.onSurface.withValues(
                      alpha: 0.12,
                    ),
                    disabledForegroundColor: colors.onSurface.withValues(
                      alpha: 0.38,
                    ),
                    shape: const CircleBorder(),
                  ),
                  icon: AnimatedSwitcher(
                    duration: AppMotion.of(context, AppMotion.quick),
                    transitionBuilder: (child, animation) =>
                        ScaleTransition(scale: animation, child: child),
                    child: Icon(
                      stop ? AppIcons.stopGenerating : AppIcons.send,
                      key: ValueKey(stop),
                      size: stop ? 18 : 20,
                    ),
                  ),
                );
              },
            ),
          ],
        ),
      ),
    );
  }
}
