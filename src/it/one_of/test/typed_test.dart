import 'dart:convert';

import 'package:openapi_dart_common/openapi.dart' show DeserialisationError;
import 'package:pastry_api/api.dart';
import 'package:test/test.dart';

Map<String, dynamic> _json(Object? value) => jsonDecode(jsonEncode(value));

Pastry _pastry([Map<String, dynamic> extra = const {}]) => Pastry.fromJson(
  _json({'name': 'kwong pastry', 'strict': 'char-siu', ...extra}),
);

void main() {
  for (final value in [true, false, 5, 1.5, 'หลิงหลิง', '', null]) {
    test('$value survives a round trip', () {
      final pastry = _pastry({'value': value});

      expect(pastry.value.asRaw, value);
      expect(pastry.value.isNull, value == null);
      expect(pastry.value.asBoolean, value is bool ? value : null);
      expect(pastry.value.asNumber, value is num ? value : null);
      expect(pastry.value.asString, value is String ? value : null);
      expect(_json(LocalApiClient.serialize(pastry))['value'], value);
      expect(pastry.copyWith(), pastry);
      expect(pastry.copyWith().hashCode, pastry.hashCode);
    });
  }

  test('code written for dynamic values still works', () {
    final Object? value = _pastry({'value': true}).value;
    expect(value as bool, true);
    expect('${PastryValue('tofu')}', 'tofu');
    expect(jsonEncode({'value': PastryValue('tofu')}), '{"value":"tofu"}');
  });

  test('values are created and compared by what they hold', () {
    expect(PastryValue('orm') == PastryValue('orm'), true);
    expect(PastryValue('orm') == PastryValue('ling'), false);
    expect(PastryValue.maybe(null), null);
    expect(PastryValue.maybe(6).asNumber, 6);
  });

  test('only what the API allows can be held', () {
    expect(() => PastryValue(['tofu']), throwsArgumentError);
    expect(() => StrictValue(true), throwsArgumentError);
    expect(() => _pastry({'value': ['tofu']}), throwsFormatException);
    expect(StrictValue(7).asNumber, 7);
  });

  test('a required value has to be there', () {
    expect(
      () => Pastry.fromJson({'name': 'kwong pastry'}),
      throwsA(isA<DeserialisationError>()),
    );
  });

  test('lists and maps are typed and compared by content', () {
    final list = _pastry({'config': ['fiona', 'chago']});
    final map = _pastry({'config': {'uni': 'cat'}});

    expect(list.config.asList, ['fiona', 'chago']);
    expect(list.config.asMap, null);
    expect(map.config.asMap?['uni'], 'cat');
    expect(list, _pastry({'config': ['fiona', 'chago']}));
    expect(list.hashCode, _pastry({'config': ['fiona', 'chago']}).hashCode);
    expect(list, isNot(map));
    expect(_json(LocalApiClient.serialize(map))['config'], {'uni': 'cat'});
  });

  test('collections of values, some of which can be null', () {
    final raw = {
      'values': [true, null, 5],
      'stricts': ['ling', 2],
      'uniqueStricts': ['orm', 'orm', 3],
      'byName': {
        'a': 'b',
        'c': ['d'],
      },
    };
    final pastry = _pastry(raw);

    expect(pastry.values.map((v) => v.asRaw), [true, null, 5]);
    expect(pastry.stricts.first.asString, 'ling');
    expect(pastry.uniqueStricts, {StrictValue('orm'), StrictValue(3)});
    expect(pastry.byName!['c'].asList, ['d']);
    expect(pastry, _pastry(raw));
    expect(pastry.copyWith(), pastry);
    expect(_json(LocalApiClient.serialize(pastry))['values'], [true, null, 5]);
  });

  test('inline and wrapped definitions are typed too', () {
    final pastry = _pastry({'inline': true, 'wrapped': 'omu&co'});
    expect(pastry.inline.asBoolean, true);
    expect(pastry.wrapped.asString, 'omu&co');
    expect(_pastry().wrapped.isNull, true);
    expect(_pastry().preset.asString, 'tofu');
    expect(
      Pastry(name: 'orm', strict: StrictValue(1)).preset,
      PastryPreset('tofu'),
    );
  });

  test('sets, and a field with the same name as the operator parameter', () {
    final raw = {
      'other': 'juad',
      'names': ['ling', 'orm', 'orm'],
      'counts': [1, 1, 2],
    };
    final meow = Meow.fromJson(_json(raw));
    expect(meow.names, {'ling', 'orm'});
    expect(meow.counts, {1, 2});
    expect(meow, Meow.fromJson(_json(raw)));
    expect(meow, isNot(meow.copyWith(other: 'Fwend')));
    expect(_json(meow.toJson())['names'], ['ling', 'orm']);
  });

  test('objects without any properties hold the json', () {
    final raw = {'uni': 'cat'};
    final anything = AnythingElse.fromJson(raw);
    expect(anything.toJson(), raw);
    expect(anything.copyWith().toJson(), raw);
    expect(anything, AnythingElse.fromJson({'uni': 'cat'}));
    expect(
      anything.hashCode,
      AnythingElse.fromJson({'uni': 'cat'}).hashCode,
    );
    expect(anything, isNot(AnythingElse.fromJson({'uni': 'dog'})));

    // the json is in the class this one extends
    final child = AnythingAgain.fromJson(raw);
    expect(child.toJson(), raw);
    expect(child.copyWith().toJson(), raw);
    expect('$child', contains('cat'));
  });

  group('a discriminator', () {
    final tuna = {'kind': 'tuna', 'tins': 2};
    final roast = {'kind': 'roast-chicken', 'name': 'Abu Chicken Kwong'};

    test('comes from the mapping, the enum, or the name of the schema', () {
      expect(CatFood.fromJson(tuna), isA<Tuna>());
      expect(CatFood.fromJson({'kind': 'tuna-in-jelly'}), isA<Tuna>());
      expect(CatFood.fromJson(roast), isA<Chicken>());
      expect(CatFood.fromJson({'kind': 'Salmon'}), isA<Salmon>());
    });

    test('has to be one we know', () {
      for (final json in [
        {'kind': 'tofu'},
        <String, dynamic>{},
      ]) {
        expect(() => CatFood.fromJson(json), throwsFormatException);
      }
    });

    test('lets you switch on it, or ask for one', () {
      final food = CatFood.fromJson(roast);
      final name = switch (food) {
        Tuna() => 'tuna',
        Chicken(:final name) => name,
        Salmon() => 'salmon',
      };
      expect(name, 'Abu Chicken Kwong');
      expect(food.asChicken?.name, 'Abu Chicken Kwong');
      expect(food.asTuna, null);
      expect(Bowl().food.asTuna, null);
    });

    test('works in fields, lists and maps', () {
      final raw = {
        'food': tuna,
        'snack': roast,
        'leftovers': [tuna, null, roast],
        'byCat': {'uni': roast},
        'size': 1.5,
      };
      final bowl = Bowl.fromJson(_json(raw));

      expect(bowl.food.asTuna?.tins, 2);
      expect(bowl.snack.asChicken?.name, 'Abu Chicken Kwong');
      expect(bowl.leftovers[1], null);
      expect(bowl.byCat?['uni'], isA<Chicken>());
      expect(bowl.size.asNumber, 1.5);
      expect(_json(LocalApiClient.serialize(bowl)), raw);
      expect(bowl.copyWith(), bowl);
      expect(LocalApiClient.deserialize(raw, 'Bowl'), bowl);
      expect(LocalApiClient.deserialize([tuna], 'List<CatFood>'), [bowl.food]);
    });
  });
}
