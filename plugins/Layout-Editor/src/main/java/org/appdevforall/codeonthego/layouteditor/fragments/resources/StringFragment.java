package org.appdevforall.codeonthego.layouteditor.fragments.resources;

import android.os.Bundle;
import android.util.Log;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper;
import org.appdevforall.codeonthego.layouteditor.LayoutEditorPlugin;
import org.appdevforall.codeonthego.layouteditor.ProjectFile;
import org.appdevforall.codeonthego.layouteditor.R;
import org.appdevforall.codeonthego.layouteditor.adapters.StringResourceAdapter;
import org.appdevforall.codeonthego.layouteditor.adapters.models.ValuesItem;
import org.appdevforall.codeonthego.layouteditor.databinding.FragmentResourcesBinding;
import org.appdevforall.codeonthego.layouteditor.databinding.LayoutValuesItemDialogBinding;
import org.appdevforall.codeonthego.layouteditor.utils.Constants;
import org.appdevforall.codeonthego.layouteditor.tools.ValuesResourceParser;
import org.appdevforall.codeonthego.layouteditor.utils.NameErrorChecker;
import org.appdevforall.codeonthego.layouteditor.utils.ProjectResolver;
import org.appdevforall.codeonthego.layouteditor.utils.SBUtils;

import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.ArrayList;
import java.util.List;

/*
 * @authors: @raredeveloperofc and @itsvks19;
 */
public class StringFragment extends Fragment {
  private FragmentResourcesBinding binding;
  private StringResourceAdapter adapter;
  private RecyclerView mRecyclerView;
  private ExecutorService executor;
  private static final String TAG = "StringFragment";
  private List<ValuesItem> stringList = new ArrayList<>();
  ValuesResourceParser stringParser;

  public static StringFragment newInstance(ProjectFile project) {
    StringFragment fragment = new StringFragment();
    Bundle args = new Bundle();
    args.putParcelable(Constants.EXTRA_KEY_PROJECT, project);
    fragment.setArguments(args);
    return fragment;
  }

  @Override
  public android.view.View onCreateView(
      @NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    binding = FragmentResourcesBinding.inflate(
        PluginFragmentHelper.getPluginInflater(LayoutEditorPlugin.PLUGIN_ID, inflater), container, false);
    return binding.getRoot();
  }

  @Override
  public void onViewCreated(View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);
    ProjectFile project = ProjectResolver.getValidProjectOrShowError(getArguments(), view);
    if (project == null) return;

    mRecyclerView = binding.recyclerView;
    mRecyclerView.setLayoutManager(
        new LinearLayoutManager(requireContext(), RecyclerView.VERTICAL, false));

    Log.d(TAG, "Loading strings from: " + project.getStringsPath());
    executor = Executors.newSingleThreadExecutor();
    executor.execute(() -> {
      try {
        loadStringsFromXML(project.getStringsPath());
        Log.d(TAG, "Loaded " + stringList.size() + " strings");
      } catch (FileNotFoundException e) {
        Log.w(TAG, "strings.xml not found: " + project.getStringsPath());
      } catch (Exception e) {
        Log.e(TAG, "Failed to load strings", e);
      }
      view.post(() -> {
        if (binding == null) return;
        adapter = new StringResourceAdapter(project, stringList);
        mRecyclerView.setAdapter(adapter);
        Log.d(TAG, "String adapter set with " + stringList.size() + " items");
      });
    });
  }

  @Override
  public void onDestroyView() {
    super.onDestroyView();
    if (executor != null) executor.shutdownNow();
    binding = null;
  }

  /*
   * @param filePath = Current project strings file path;
   */
  public void loadStringsFromXML(String filePath) throws FileNotFoundException {
    try (InputStream stream = new FileInputStream(filePath)) {
      stringParser = new ValuesResourceParser(stream, ValuesResourceParser.TAG_STRING);
      stringList = stringParser.getValuesList();
    } catch (FileNotFoundException e) {
      throw e;
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  public void addString() {
    MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(requireContext());
    builder.setTitle(R.string.new_string_dialog_title);

    LayoutValuesItemDialogBinding bind = LayoutValuesItemDialogBinding.inflate(getLayoutInflater());
    TextInputLayout ilName = bind.textInputLayoutName;
    TextInputLayout ilValue = bind.textInputLayoutValue;
    TextInputEditText etName = bind.textinputName;
    TextInputEditText etValue = bind.textinputValue;

    builder.setView(bind.getRoot());

    builder.setPositiveButton(
        R.string.add,
        (dlg, i) -> {
          // Create new StringItem(ValuesItem) instance
          var stringItem =
              new ValuesItem(etName.getText().toString(), etValue.getText().toString());
          // Add stringItem in stringList
          stringList.add(stringItem);
          adapter.notifyItemInserted(stringList.indexOf(stringItem));
          // Generate code from all strings in list
          adapter.generateStringsXml();
        });
    builder.setNegativeButton(R.string.cancel, null);

    AlertDialog dialog = builder.create();
    dialog.show();

    etName.addTextChangedListener(
        new TextWatcher() {

          @Override
          public void beforeTextChanged(CharSequence p1, int p2, int p3, int p4) {}

          @Override
          public void onTextChanged(CharSequence p1, int p2, int p3, int p4) {}

          @Override
          public void afterTextChanged(Editable p1) {
            NameErrorChecker.checkForValues(
                etName.getText().toString(), ilName, dialog, stringList);
          }
        });
    NameErrorChecker.checkForValues(etName.getText().toString(), ilName, dialog, stringList);
  }
}
