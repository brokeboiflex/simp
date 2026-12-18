package com.anytech.simp.core;

import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

/** A setup checklist step: done steps show a check, the current one opens its action, later ones wait dimmed. */
public final class SetupStep {
    public enum State { DONE, CURRENT, LATER }

    private SetupStep() {}

    public static View add(ViewGroup list) {
        View row = LayoutInflater.from(list.getContext()).inflate(R.layout.simp_setup_step, list, false);
        list.addView(row);
        return row;
    }

    /** caption and action may be null; the action shows only while the step is current. */
    public static void bind(View row, int number, CharSequence title, CharSequence caption, State state,
                            CharSequence action, View.OnClickListener onClick) {
        TextView indicator = row.findViewById(R.id.simpStepIndicator);
        indicator.setText(state == State.DONE ? "" : String.valueOf(number));
        indicator.setBackgroundResource(themeResource(row, state == State.DONE ? R.attr.simpStepDone : R.attr.simpStepOpen));
        TextView titleView = row.findViewById(R.id.simpStepTitle);
        titleView.setText(title);
        titleView.setContentDescription(state == State.DONE ? title + ", done" : null);
        TextView captionView = row.findViewById(R.id.simpStepCaption);
        captionView.setText(caption);
        captionView.setVisibility(caption == null ? View.GONE : View.VISIBLE);
        Button button = action(row);
        button.setText(action);
        button.setOnClickListener(onClick);
        actions(row).setVisibility(state == State.CURRENT && action != null ? View.VISIBLE : View.GONE);
        row.setAlpha(state == State.LATER ? 0.5f : 1f);
    }

    public static Button action(View row) { return row.findViewById(R.id.simpStepAction); }

    /** The current step's buttons; a host adds a secondary button here. */
    public static ViewGroup actions(View row) { return row.findViewById(R.id.simpStepActions); }

    private static int themeResource(View view, int attr) {
        TypedValue value = new TypedValue();
        view.getContext().getTheme().resolveAttribute(attr, value, true);
        return value.resourceId;
    }
}
