import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/plugins/persistent.dart';
import 'package:fl_clash/plugins/persistent_api.dart';
import 'package:fl_clash/providers/config.dart';
import 'package:fl_clash/providers/state.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:path/path.dart';

class PersistentSettings {
  const PersistentSettings({
    required this.enabled,
    required this.packages,
    required this.blockQuic,
    required this.blockIpv6,
    required this.secret,
  });

  factory PersistentSettings.fromJson(Map<String, dynamic> json) {
    return PersistentSettings(
      enabled: json['enabled'] as bool? ?? false,
      packages: (json['packages'] as List<dynamic>? ?? const [])
          .whereType<String>()
          .toList(),
      blockQuic: json['blockQuic'] as bool? ?? false,
      blockIpv6: json['blockIpv6'] as bool? ?? true,
      secret: json['secret'] as String? ?? '',
    );
  }

  static const empty = PersistentSettings(
    enabled: false,
    packages: [],
    blockQuic: false,
    blockIpv6: true,
    secret: '',
  );

  final bool enabled;
  final List<String> packages;
  final bool blockQuic;
  final bool blockIpv6;
  final String secret;

  PersistentSettings copyWith({
    bool? enabled,
    List<String>? packages,
    bool? blockQuic,
    bool? blockIpv6,
    String? secret,
  }) {
    return PersistentSettings(
      enabled: enabled ?? this.enabled,
      packages: packages ?? this.packages,
      blockQuic: blockQuic ?? this.blockQuic,
      blockIpv6: blockIpv6 ?? this.blockIpv6,
      secret: secret ?? this.secret,
    );
  }

  Map<String, dynamic> toJson() => {
    'enabled': enabled,
    'packages': packages,
    'blockQuic': blockQuic,
    'blockIpv6': blockIpv6,
    'secret': secret,
  };
}

class PersistentProxyState {
  const PersistentProxyState({
    required this.settings,
    required this.status,
    required this.rootAvailable,
    required this.busy,
    this.lastError,
  });

  static const initial = PersistentProxyState(
    settings: PersistentSettings.empty,
    status: PersistentStatus.empty,
    rootAvailable: null,
    busy: false,
  );

  final PersistentSettings settings;
  final PersistentStatus status;
  final bool? rootAvailable;
  final bool busy;
  final String? lastError;

  PersistentProxyState copyWith({
    PersistentSettings? settings,
    PersistentStatus? status,
    bool? rootAvailable,
    bool? busy,
    String? lastError,
    bool clearError = false,
  }) {
    return PersistentProxyState(
      settings: settings ?? this.settings,
      status: status ?? this.status,
      rootAvailable: rootAvailable ?? this.rootAvailable,
      busy: busy ?? this.busy,
      lastError: clearError ? null : (lastError ?? this.lastError),
    );
  }
}

final persistentProxyProvider =
    NotifierProvider<PersistentProxyController, PersistentProxyState>(
      PersistentProxyController.new,
    );

class PersistentProxyController extends Notifier<PersistentProxyState> {
  bool _initialized = false;

  @override
  PersistentProxyState build() {
    ref.listen(patchClashConfigProvider.select((s) => s.mode), (prev, next) {
      if (prev != next && state.status.controllerOk) {
        unawaited(
          PersistentApi.setMode(next, secret: state.settings.secret),
        );
      }
    });
    if (!_initialized) {
      _initialized = true;
      Future.microtask(reconcile);
    }
    return PersistentProxyState.initial;
  }

  Future<File> _settingsFile() async {
    final home = await appPath.homeDirPath;
    return File(join(home, 'persistent_settings.json'));
  }

  String _generateSecret() {
    final rng = Random.secure();
    const chars = 'abcdefghijklmnopqrstuvwxyz0123456789';
    return List.generate(24, (_) => chars[rng.nextInt(chars.length)]).join();
  }

  Future<PersistentSettings> _loadSettings() async {
    final file = await _settingsFile();
    var settings = PersistentSettings.empty;
    if (await file.exists()) {
      try {
        final decoded = json.decode(await file.readAsString());
        if (decoded is Map<String, dynamic>) {
          settings = PersistentSettings.fromJson(decoded);
        }
      } catch (_) {}
    }
    if (settings.secret.isEmpty) {
      settings = settings.copyWith(secret: _generateSecret());
      await _saveSettings(settings);
    }
    return settings;
  }

  Future<void> _saveSettings(PersistentSettings settings) async {
    final file = await _settingsFile();
    await file.parent.create(recursive: true);
    final tmp = File('${file.path}.tmp');
    await tmp.writeAsString(json.encode(settings.toJson()), flush: true);
    await tmp.rename(file.path);
  }

  Future<String?> _buildConfigYaml(String secret) async {
    final home = await appPath.homeDirPath;
    final generatedFile = File(join(home, 'config.yaml'));
    String? raw;
    if (await generatedFile.exists()) {
      raw = await generatedFile.readAsString();
    } else {
      final profileId = ref.read(currentProfileIdProvider);
      if (profileId != null) {
        final profileFile = File(
          await appPath.getProfilePath(profileId.toString()),
        );
        if (await profileFile.exists()) {
          raw = await profileFile.readAsString();
        }
      }
    }
    if (raw == null || raw.trim().isEmpty) {
      return null;
    }

    final loaded = loadPlainYaml(raw);
    if (loaded is! Map) {
      return null;
    }
    final map = Map<String, Object?>.from(loaded);
    map['mixed-port'] = 7890;
    map['tproxy-port'] = 7893;
    map['routing-mark'] = 0x20020000;
    map['mode'] = ref.read(patchClashConfigProvider).mode.name;
    map['interface-name'] = '';
    map['tcp-concurrent'] = true;
    map['keep-alive-interval'] = 20;
    map['external-controller'] = PersistentApi.controllerAddr;
    map['secret'] = secret;
    map['tun'] = {'enable': false};

    final dnsRaw = map['dns'];
    final dns = dnsRaw is Map
        ? Map<String, Object?>.from(dnsRaw)
        : <String, Object?>{};
    dns['enable'] = true;
    dns['listen'] = '127.0.0.1:1053';
    dns['enhanced-mode'] = 'fake-ip';
    dns.putIfAbsent('nameserver', () => ['223.5.5.5', '119.29.29.29']);
    map['dns'] = dns;

    final snifferRaw = map['sniffer'];
    if (snifferRaw is! Map || snifferRaw['enable'] != true) {
      map['sniffer'] = {
        'enable': true,
        'sniff': {
          'HTTP': {'ports': [80, '8080-8880'], 'override-destination': true},
          'TLS': {'ports': [443, 8443]},
        },
      };
    }

    return yaml.encode(map);
  }

  Future<void> _syncAllSelectedProxies(String secret) async {
    await PersistentApi.setMode(
      ref.read(patchClashConfigProvider).mode,
      secret: secret,
    );
    final profile = ref.read(currentProfileProvider);
    if (profile == null) {
      return;
    }
    for (final entry in profile.selectedMap.entries) {
      if (entry.value.isNotEmpty) {
        final ok = await PersistentApi.selectProxy(
          entry.key,
          entry.value,
          secret: secret,
        );
        if (!ok) {
          commonPrint.log(
            'persistent sync proxy failed: ${entry.key} -> ${entry.value}',
            logLevel: LogLevel.warning,
          );
        }
      }
    }
  }

  Future<void> reconcile() async {
    final plugin = persistentProxy;
    if (plugin == null) {
      return;
    }
    state = state.copyWith(busy: true, clearError: true);
    try {
      final settings = await _loadSettings();
      final rootOk = state.rootAvailable ?? await plugin.checkRoot();
      if (!rootOk) {
        state = state.copyWith(
          settings: settings,
          rootAvailable: false,
          busy: false,
        );
        return;
      }
      final configYaml = await _buildConfigYaml(settings.secret);
      final st = await plugin.reconcile(configYaml: configYaml);
      final syncedSettings = settings.copyWith(enabled: st.enabled);
      if (syncedSettings.enabled != settings.enabled) {
        await _saveSettings(syncedSettings);
      }
      if (st.controllerOk) {
        unawaited(_syncAllSelectedProxies(syncedSettings.secret));
      }
      state = state.copyWith(
        settings: syncedSettings,
        status: st,
        rootAvailable: true,
        busy: false,
        lastError: st.error,
      );
    } catch (e) {
      state = state.copyWith(busy: false, lastError: e.toString());
    }
  }

  Future<void> setEnabled(bool enabled) async {
    final plugin = persistentProxy;
    if (plugin == null) {
      return;
    }
    state = state.copyWith(busy: true, clearError: true);
    try {
      final settings = await _loadSettings();
      if (enabled) {
        final configYaml = await _buildConfigYaml(settings.secret);
        if (configYaml == null) {
          state = state.copyWith(
            busy: false,
            lastError: 'No active profile config found',
          );
          return;
        }
        final next = settings.copyWith(enabled: true);
        await _saveSettings(next);
        final st = await plugin.enable(
          configYaml: configYaml,
          packages: next.packages,
          blockQuic: next.blockQuic,
          blockIpv6: next.blockIpv6,
          secret: next.secret,
        );
        final finalSettings = next.copyWith(enabled: st.enabled);
        await _saveSettings(finalSettings);
        if (st.controllerOk) {
          unawaited(_syncAllSelectedProxies(finalSettings.secret));
        }
        state = state.copyWith(
          settings: finalSettings,
          status: st,
          busy: false,
          lastError: st.error,
        );
      } else {
        final next = settings.copyWith(enabled: false);
        await _saveSettings(next);
        final st = await plugin.disable();
        state = state.copyWith(
          settings: next,
          status: st,
          busy: false,
          lastError: st.error,
        );
      }
    } catch (e) {
      state = state.copyWith(busy: false, lastError: e.toString());
    }
  }

  Future<void> updateOptions({
    List<String>? packages,
    bool? blockQuic,
    bool? blockIpv6,
  }) async {
    final plugin = persistentProxy;
    if (plugin == null) {
      return;
    }
    state = state.copyWith(busy: true, clearError: true);
    try {
      final current = await _loadSettings();
      final next = current.copyWith(
        packages: packages,
        blockQuic: blockQuic,
        blockIpv6: blockIpv6,
      );
      await _saveSettings(next);
      final st = await plugin.reloadPackages(
        packages: next.packages,
        blockQuic: next.blockQuic,
        blockIpv6: next.blockIpv6,
      );
      state = state.copyWith(
        settings: next,
        status: st,
        busy: false,
        lastError: st.error,
      );
    } catch (e) {
      state = state.copyWith(busy: false, lastError: e.toString());
    }
  }

  Future<void> forceClean() async {
    final plugin = persistentProxy;
    if (plugin == null) {
      return;
    }
    state = state.copyWith(busy: true, clearError: true);
    try {
      final current = await _loadSettings();
      final next = current.copyWith(enabled: false);
      await _saveSettings(next);
      final st = await plugin.forceClean();
      state = state.copyWith(
        settings: next,
        status: st,
        busy: false,
        lastError: st.error,
      );
    } catch (e) {
      state = state.copyWith(busy: false, lastError: e.toString());
    }
  }
}
