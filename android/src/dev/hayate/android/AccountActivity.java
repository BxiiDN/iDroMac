package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** "Apple Account", from a running Mac's menu: which of iCloud's mail, calendar and contacts to add to it ({@link AppleAccount}).
 *  The answer goes back to the Mac's screen, which types the rest. */
public final class AccountActivity extends Activity {
    private static final String PASSWORDS = "https://account.apple.com/account/manage";

    private EditText account, mail;
    private boolean wantsMail = true, wantsCalendar = true, wantsContacts = true;
    private TextView problem;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            wantsMail = saved.getBoolean("m", true);
            wantsCalendar = saved.getBoolean("c", true);
            wantsContacts = saved.getBoolean("k", true);
        }
        Ui.Page page = new Ui.Page(this, getString(R.string.menu_apple_account), getString(R.string.acc_subtitle));
        LinearLayout[] columns = page.columns();
        LinearLayout col = columns[0];

        col.addView(Ui.heading(this, R.drawable.ic_account, getString(R.string.acc_yours)));
        LinearLayout c = Ui.card(this);
        account = field(c, R.string.acc_email, saved != null ? saved.getString("a", "") : "");
        mail = field(c, R.string.acc_mail_address, saved != null ? saved.getString("i", "") : "");
        Switch m = Ui.toggleRow(c, getString(R.string.acc_mail), null, wantsMail);
        m.setOnCheckedChangeListener((b, on) -> wantsMail = on);
        Switch k = Ui.toggleRow(c, getString(R.string.acc_calendar), null, wantsCalendar);
        k.setOnCheckedChangeListener((b, on) -> wantsCalendar = on);
        Switch p = Ui.toggleRow(c, getString(R.string.acc_contacts), null, wantsContacts);
        p.setOnCheckedChangeListener((b, on) -> wantsContacts = on);
        col.addView(c);
        problem = Ui.text(this, "", 14, Ui.BAD);
        problem.setPadding(Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6), 0);
        col.addView(problem);

        col = columns[1];
        col.addView(Ui.heading(this, R.drawable.ic_info, getString(R.string.acc_password)));
        LinearLayout how = words(getString(R.string.acc_password_note, getString(R.string.menu_type_copied)));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.bottomMargin = Ui.dp(this, 16);
        how.addView(Ui.button(this, R.drawable.ic_open, getString(R.string.acc_create), Ui.SELECTED, v -> passwords()), bp);
        col.addView(how);
        col.addView(Ui.heading(this, R.drawable.ic_warning, getString(R.string.acc_not)));
        col.addView(words(getString(R.string.acc_not_note)));

        page.footer(Ui.button(this, R.drawable.ic_add, getString(R.string.acc_add), Ui.PRIMARY, v -> add()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("a", account.getText().toString());
        out.putString("i", mail.getText().toString());
        out.putBoolean("m", wantsMail);
        out.putBoolean("c", wantsCalendar);
        out.putBoolean("k", wantsContacts);
    }

    private LinearLayout words(String s) {
        LinearLayout c = Ui.card(this);
        TextView t = Ui.text(this, s, 14, Ui.TEXT);
        t.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 16));
        c.addView(t);
        return c;
    }

    private EditText field(LinearLayout card, int label, String value) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        TextView t = Ui.text(this, getString(label), 12.5f, Ui.DIM);
        t.setPadding(0, Ui.dp(this, 12), 0, 0);
        l.addView(t);
        EditText e = Ui.field(this, value, null);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        e.setFilters(new InputFilter[] {new InputFilter.LengthFilter(120)});
        e.setContentDescription(getString(label));
        e.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 12));
        l.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.addRow(card, l);
        return e;
    }

    private void passwords() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(PASSWORDS)));
        } catch (android.content.ActivityNotFoundException e) {
            problem.setText(PASSWORDS);
        }
    }

    private void add() {
        AppleAccount.Wish w = new AppleAccount.Wish();
        w.account = account.getText().toString().trim();
        w.mail = mail.getText().toString().trim();
        if (w.mail.isEmpty() && AppleAccount.isICloud(w.account)) w.mail = w.account;
        if (!AppleAccount.isAddress(w.account) || !w.mail.isEmpty() && !AppleAccount.isAddress(w.mail)) {
            problem.setText(R.string.acc_bad_email);
            return;
        }
        w.wantsMail = wantsMail && !w.mail.isEmpty(); // an account with another address may have no iCloud Mail
        w.wantsCalendar = wantsCalendar;
        w.wantsContacts = wantsContacts;
        if (!w.wantsMail && !w.wantsCalendar && !w.wantsContacts) {
            problem.setText(R.string.acc_nothing);
            return;
        }
        setResult(RESULT_OK, new Intent().putExtra("account", w.account).putExtra("mail", w.mail)
            .putExtra("wantsMail", w.wantsMail).putExtra("wantsCalendar", w.wantsCalendar).putExtra("wantsContacts", w.wantsContacts));
        finish();
    }
}
