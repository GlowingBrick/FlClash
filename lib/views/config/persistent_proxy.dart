import 'dart:async';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:fl_clash/ui/icons/icons.dart';
import 'package:fl_clash/views/access.dart';
import 'package:fl_clash/widgets/widgets.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

class PersistentProxySection extends ConsumerWidget {
  const PersistentProxySection({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l10n = context.appLocalizations;
    final state = ref.watch(persistentProxyProvider);
    final subtitle = state.settings.enabled
        ? (state.status.coreAlive
              ? 'PID ${state.status.corePid ?? '-'} • ${state.status.activeUids.length} UIDs'
              : l10n.persistentProxyDesc)
        : l10n.persistentProxyDesc;

    return generateSection(
      items: [
        ListItem.open(
          leading: const GlyphIcon(AppGlyphs.vpn),
          title: Text(l10n.persistentProxy),
          subtitle: Text(subtitle),
          widget: const PersistentProxyView(),
        ),
      ],
    );
  }
}

class PersistentProxyView extends ConsumerStatefulWidget {
  const PersistentProxyView({super.key});

  @override
  ConsumerState<PersistentProxyView> createState() =>
      _PersistentProxyViewState();
}

class _PersistentProxyViewState extends ConsumerState<PersistentProxyView> {
  @override
  void initState() {
    super.initState();
    Future.microtask(() {
      unawaited(ref.read(persistentProxyProvider.notifier).reconcile());
      if (ref.read(packagesProvider).isEmpty) {
        unawaited(ref.read(systemActionProvider.notifier).getPackages());
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.appLocalizations;
    final state = ref.watch(persistentProxyProvider);
    final notifier = ref.read(persistentProxyProvider.notifier);
    final st = state.status;

    final statusSummary = state.rootAvailable == false
        ? l10n.persistentProxyRootUnavailable
        : 'Core: ${st.coreAlive ? 'PID ${st.corePid}' : 'OFF'} | '
              'API: ${st.controllerOk ? 'OK' : 'OFF'} | '
              'Rules: ${st.rulesActive ? 'ON (${st.activeUids.length} UIDs)' : 'OFF'}';

    return Scaffold(
      title: l10n.persistentProxy,
      body: ListView(
        padding: context.listInsets.page().copyWith(
          top: context.sectionsTopPadding,
          bottom: 16 + context.bottomInset,
        ),
        children: [
          generateSection(
            items: [
              ListItem.toggle(
                title: Text(l10n.persistentProxyEnable),
                subtitle: Text(l10n.persistentProxyDesc),
                value: state.settings.enabled,
                onChanged: state.busy
                    ? null
                    : (value) => unawaited(notifier.setEnabled(value)),
              ),
              ListItem.open(
                title: Text(l10n.persistentProxyApps),
                subtitle: Text('${state.settings.packages.length}'),
                widget: const _PersistentAppsView(),
              ),
              ListItem.toggle(
                title: Text(l10n.persistentProxyBlockQuic),
                value: state.settings.blockQuic,
                onChanged: state.busy
                    ? null
                    : (value) =>
                          unawaited(notifier.updateOptions(blockQuic: value)),
              ),
              ListItem.toggle(
                title: Text(l10n.persistentProxyBlockIpv6),
                value: state.settings.blockIpv6,
                onChanged: state.busy
                    ? null
                    : (value) =>
                          unawaited(notifier.updateOptions(blockIpv6: value)),
              ),
            ],
          ),
          generateSection(
            title: l10n.persistentProxyStatus,
            items: [
              ListItem(
                title: Text(statusSummary),
                subtitle: state.lastError != null
                    ? Text(state.lastError!)
                    : null,
                onTap: state.busy ? null : () => unawaited(notifier.reconcile()),
              ),
              ListItem(
                title: Text(l10n.persistentProxyClean),
                onTap: state.busy
                    ? null
                    : () => unawaited(notifier.forceClean()),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _PersistentAppsView extends ConsumerStatefulWidget {
  const _PersistentAppsView();

  @override
  ConsumerState<_PersistentAppsView> createState() =>
      _PersistentAppsViewState();
}

class _PersistentAppsViewState extends ConsumerState<_PersistentAppsView> {
  String _query = '';

  @override
  Widget build(BuildContext context) {
    final l10n = context.appLocalizations;
    final packages = ref.watch(packagesProvider);
    final selected = ref.watch(
      persistentProxyProvider.select((s) => s.settings.packages),
    );
    final selectedSet = selected.toSet();
    final lower = _query.trim().toLowerCase();
    final filtered =
        packages.where((pkg) {
          if (lower.isEmpty) {
            return true;
          }
          return pkg.label.toLowerCase().contains(lower) ||
              pkg.packageName.toLowerCase().contains(lower);
        }).toList()..sort((a, b) {
          final aSel = selectedSet.contains(a.packageName);
          final bSel = selectedSet.contains(b.packageName);
          if (aSel != bSel) {
            return aSel ? -1 : 1;
          }
          return a.label.compareTo(b.label);
        });

    return Scaffold(
      title: l10n.persistentProxyApps,
      searchState: AppBarSearchState(
        onSearch: (value) => setState(() => _query = value),
      ),
      searchInBar: true,
      body: ListView.builder(
        padding: EdgeInsets.only(
          top: context.contentTopPadding,
          bottom: 16 + context.bottomInset,
        ),
        itemCount: filtered.length,
        itemBuilder: (_, index) {
          final Package pkg = filtered[index];
          final isSelected = selectedSet.contains(pkg.packageName);
          return PackageListItem(
            package: pkg,
            value: isSelected,
            onChanged: (checked) {
              final next = Set<String>.from(selectedSet);
              if (checked == true) {
                next.add(pkg.packageName);
              } else {
                next.remove(pkg.packageName);
              }
              unawaited(
                ref
                    .read(persistentProxyProvider.notifier)
                    .updateOptions(packages: next.toList()),
              );
            },
          );
        },
      ),
    );
  }
}
