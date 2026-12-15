package com.onebitmonochrome.blacksbbox.view.list

import androidx.lifecycle.MutableLiveData
import com.onebitmonochrome.blacksbbox.bean.InstalledAppBean
import com.onebitmonochrome.blacksbbox.data.AppsRepository
import com.onebitmonochrome.blacksbbox.view.base.BaseViewModel


class ListViewModel(private val repo: AppsRepository) : BaseViewModel() {

    val appsLiveData = MutableLiveData<List<InstalledAppBean>>()

    val loadingLiveData = MutableLiveData<Boolean>()

    fun getInstallAppList(userID: Int) {
        launchOnUI {
            loadingLiveData.postValue(true)
            repo.previewInstallList()
            repo.getInstalledAppList(userID, loadingLiveData, appsLiveData)
        }
    }
}
