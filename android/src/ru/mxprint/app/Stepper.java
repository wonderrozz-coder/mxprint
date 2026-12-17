package ru.mxprint.app;

import android.content.Context;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Поле числовой настройки с видимыми кнопками «−» и «+».
 * Работает и набором с клавиатуры; значение ограничивается диапазоном.
 */
public final class Stepper extends LinearLayout {

    public interface OnValueChangedListener {
        void onValueChanged(double value);
    }

    private double min;
    private double max;
    private double step;
    private int decimals = 1;
    private String suffix = "";
    private double value;
    private boolean silent;
    private OnValueChangedListener listener;

    private Button minusButton;
    private Button plusButton;
    private EditText edit;
    private TextView suffixView;

    public Stepper(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    private float dp(float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private void init(Context context) {
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setBackgroundResource(R.drawable.bg_field);

        minusButton = makeStepButton(context, "−", false);
        plusButton = makeStepButton(context, "+", true);

        edit = new EditText(context);
        edit.setBackground(null);
        edit.setGravity(Gravity.CENTER);
        edit.setSingleLine(true);
        edit.setTextColor(getResources().getColor(R.color.text));
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        edit.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        edit.setPadding(0, 0, 0, 0);
        edit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        edit.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        edit.setSelectAllOnFocus(true);
        LayoutParams editLp = new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        edit.setLayoutParams(editLp);

        suffixView = new TextView(context);
        suffixView.setTextColor(getResources().getColor(R.color.muted));
        suffixView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        suffixView.setGravity(Gravity.CENTER_VERTICAL);
        suffixView.setPadding((int) dp(2), 0, (int) dp(6), 0);
        suffixView.setLayoutParams(
                new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        addView(minusButton);
        addView(edit);
        addView(suffixView);
        addView(plusButton);

        minusButton.setOnClickListener(v -> adjust(-1));
        plusButton.setOnClickListener(v -> adjust(1));

        edit.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                edit.clearFocus();
                return true;
            }
            return false;
        });
        edit.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                commitFromText();
                showValue();
            }
        });
        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (silent) {
                    return;
                }
                Double parsed = parse(s.toString());
                if (parsed == null) {
                    return;
                }
                double clamped = clamp(parsed);
                if (clamped != value) {
                    value = clamped;
                    notifyChanged();
                }
            }
        });
    }

    private Button makeStepButton(Context context, String text, boolean atEnd) {
        Button button = new Button(context, null, 0, R.style.StepButton);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setBackgroundResource(R.drawable.bg_step);
        button.setFocusable(true);
        LayoutParams lp = new LayoutParams((int) dp(38), ViewGroup.LayoutParams.MATCH_PARENT);
        button.setLayoutParams(lp);
        return button;
    }

    public void configure(double min, double max, double step, int decimals,
                          String suffix, double initial) {
        if (min > max) {
            throw new IllegalArgumentException("min > max");
        }
        if (step <= 0) {
            throw new IllegalArgumentException("step <= 0");
        }
        this.min = min;
        this.max = max;
        this.step = step;
        this.decimals = Math.max(0, decimals);
        this.suffix = suffix == null ? "" : suffix;
        this.suffixView.setText(this.suffix);
        this.value = clamp(initial);
        showValue();
    }

    public double getValue() {
        return value;
    }

    public void setValue(double v) {
        double clamped = clamp(v);
        boolean changed = clamped != value;
        value = clamped;
        showValue();
        if (changed) {
            notifyChanged();
        }
    }

    public void setOnValueChangedListener(OnValueChangedListener listener) {
        this.listener = listener;
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        if (edit != null) {
            edit.setEnabled(enabled);
            minusButton.setEnabled(enabled);
            plusButton.setEnabled(enabled);
            suffixView.setEnabled(enabled);
            setAlpha(enabled ? 1f : 0.55f);
        }
    }

    private void adjust(int direction) {
        edit.clearFocus();
        double next = clamp(value + direction * step);
        if (decimals == 0) {
            next = Math.rint(next);
        }
        if (next != value) {
            value = next;
            showValue();
            notifyChanged();
        }
    }

    private void commitFromText() {
        Double parsed = parse(edit.getText().toString());
        if (parsed != null) {
            double clamped = clamp(parsed);
            if (clamped != value) {
                value = clamped;
                notifyChanged();
            }
        }
    }

    private void showValue() {
        silent = true;
        try {
            String text = formatNumber(value);
            if (!text.contentEquals(edit.getText())) {
                edit.setText(text);
            }
            edit.setSelection(edit.getText().length());
        } finally {
            silent = false;
        }
    }

    private void notifyChanged() {
        if (listener != null) {
            listener.onValueChanged(value);
        }
    }

    private String formatNumber(double v) {
        if (decimals <= 0) {
            return String.format(Locale.US, "%.0f", Math.rint(v));
        }
        return String.format(Locale.US, "%." + decimals + "f", v);
    }

    private double clamp(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return min;
        }
        return Math.max(min, Math.min(max, v));
    }

    private static Double parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim().replace(',', '.').replace('−', '-');
        if (text.isEmpty() || "-".equals(text) || ".".equals(text) || "-.".equals(text)) {
            return null;
        }
        try {
            double v = Double.parseDouble(text);
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                return null;
            }
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
