import 'dart:convert';

import 'package:flutter/foundation.dart';

class PlaybackAccessToken {
  final String value;
  final String signature;

  /// Whether Twitch will suppress ads for this session.
  final bool hideAds;

  /// Quality groups restricted to subscribers.
  final List<String> restrictedQualities;

  const PlaybackAccessToken({
    required this.value,
    required this.signature,
    this.hideAds = false,
    this.restrictedQualities = const [],
  });

  static final _nonQualityNameRe = RegExp(r'^((.+_)?archives|live|chunked)');

  factory PlaybackAccessToken.fromGqlResponse(Map<String, dynamic> json) {
    final data =
        (json['data'] as Map<String, dynamic>?)?['streamPlaybackAccessToken']
            as Map<String, dynamic>?;

    if (data == null) {
      throw const FormatException(
        'streamPlaybackAccessToken missing from GQL response',
      );
    }

    final value = data['value'] as String;
    final signature = data['signature'] as String;

    var hideAds = false;
    var restricted = const <String>[];

    try {
      final payload = jsonDecode(value) as Map<String, dynamic>;

      hideAds = payload['hide_ads'] as bool? ?? false;

      final bitrates =
          (payload['chansub'] as Map<String, dynamic>?)?['restricted_bitrates']
              as List<dynamic>?;

      if (bitrates != null) {
        restricted =
            bitrates
                .whereType<String>()
                .where((name) => !_nonQualityNameRe.hasMatch(name))
                .toList();
      }
    } catch (e) {
      // Token payload format is Twitch-internal.
      // Never fail playback over optional metadata.
      debugPrint('PlaybackAccessToken: failed to parse token payload: $e');
    }

    return PlaybackAccessToken(
      value: value,
      signature: signature,
      hideAds: hideAds,
      restrictedQualities: restricted,
    );
  }
}
