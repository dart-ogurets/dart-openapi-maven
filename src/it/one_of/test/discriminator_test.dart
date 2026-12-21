import 'package:pastry_api/api.dart';
import 'package:test/test.dart';

void main() {
  test('oneOf models with a discriminator', () {
    final card = {'paymentType': 'credit_card', 'cardNumber': '4111'};
    final transfer = {'paymentType': 'bank_transfer', 'iban': 'TH66'};

    final method = PaymentMethod.fromJson(card);
    expect(method.asCreditCard?.cardNumber, '4111');
    expect(method.asBankTransfer, null);
    expect(method.toJson(), card);
    expect(LocalApiClient.serialize(method), card);

    final other = LocalApiClient.deserialize(transfer, 'PaymentMethod');
    expect(other, isA<BankTransfer>());
    expect((other as PaymentMethod).copyWith(), PaymentMethod.fromJson(transfer));
  });
}
