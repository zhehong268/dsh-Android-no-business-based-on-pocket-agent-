// Adapted from DSH Go v1.2.0 app/lib/ui/common/segmented_pill.dart.

import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../theme/theme.dart';

class PillSegment<T> {
  const PillSegment(this.value, this.label);

  final T value;
  final String label;
}

class SegmentedPill<T> extends StatelessWidget {
  const SegmentedPill({
    super.key,
    required this.segments,
    required this.selected,
    required this.onChanged,
  });

  final List<PillSegment<T>> segments;
  final T selected;
  final ValueChanged<T> onChanged;

  static const _inset = 3.0;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final dark = theme.brightness == Brightness.dark;
    final index = segments.indexWhere((segment) => segment.value == selected);
    final style = theme.textTheme.labelLarge!.copyWith(
      fontSize: 13.5,
      height: 1.2,
      letterSpacing: 0.1,
    );
    final height = math.max(
      44.0,
      MediaQuery.textScalerOf(context).scale(13.5) * 1.2 + 20,
    );
    return LayoutBuilder(
      builder: (context, constraints) {
        final width = (constraints.maxWidth - 2 * _inset) / segments.length;
        return Container(
          height: height,
          decoration: ShapeDecoration(
            color: colors.onSurface.withValues(alpha: dark ? 0.09 : 0.06),
            shape: const StadiumBorder(),
          ),
          child: Stack(
            children: [
              AnimatedPositioned(
                left: _inset + index * width,
                top: _inset,
                bottom: _inset,
                width: width,
                duration: AppMotion.of(context, AppMotion.standard),
                curve: AppMotion.std,
                child: DecoratedBox(
                  decoration: ShapeDecoration(
                    color: dark
                        ? Colors.white.withValues(alpha: 0.20)
                        : Colors.white,
                    shape: const StadiumBorder(),
                    shadows: dark
                        ? null
                        : const [
                            BoxShadow(
                              color: Color(0x14000000),
                              blurRadius: 6,
                              offset: Offset(0, 1),
                            ),
                          ],
                  ),
                ),
              ),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: _inset),
                child: Row(
                  children: [
                    for (final segment in segments)
                      Expanded(
                        child: Semantics(
                          selected: segment.value == selected,
                          inMutuallyExclusiveGroup: true,
                          child: TextButton(
                            onPressed: () {
                              if (segment.value == selected) return;
                              HapticFeedback.selectionClick();
                              onChanged(segment.value);
                            },
                            style: TextButton.styleFrom(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 6,
                              ),
                            ),
                            child: FittedBox(
                              fit: BoxFit.scaleDown,
                              child: Text(
                                segment.label,
                                maxLines: 1,
                                style: style.copyWith(
                                  fontWeight: segment.value == selected
                                      ? FontWeight.w600
                                      : FontWeight.w500,
                                  color: segment.value == selected
                                      ? colors.onSurface
                                      : colors.onSurfaceVariant,
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }
}
